/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.index.backfill;

import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.ingest.ImmutableDbBackfill;
import com.zw3rk.bean.storage.api.SettledBlockReader;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Reusable <b>safe-while-live backfill</b> infrastructure (task&nbsp;#72). It wraps the offline
 * {@link ImmutableDbBackfill} fold with the three things that make a full re-fold safe to run
 * against a live indexer:
 *
 * <ol>
 *   <li><b>Parallel / shadow.</b> The fold reads the same settled store the live system reads and
 *       writes only into a {@link BackfillTarget}'s <em>shadow</em> output — zero disruption to
 *       live reads.
 *   <li><b>Atomic swap.</b> On completion the shadow is swapped in atomically ({@code EXCHANGE
 *       TABLES} for ClickHouse, a pointer flip for a projection dir); readers never observe a
 *       half-built index, and an abort/failure leaves live exactly as it was.
 *   <li><b>Queryable progress.</b> The logged {@code [backfill]} line is promoted to a structured
 *       {@link BackfillProgress} published to a {@link BackfillProgressSink} (in-memory status
 *       board and/or {@code sentry.backfill_progress}).
 * </ol>
 *
 * <p>A concrete backfill supplies a {@link Spec}: a {@code name}, the block {@code decoder} and a
 * {@code foldSink} (the projection — what to derive from each block), the {@code target} (shadow +
 * swap), and a progress {@code sink}. Run it synchronously with {@link #run(Spec)} or in the
 * background with {@link #start(Spec)} (a virtual thread; the returned {@link Handle} exposes live
 * progress and an {@link Handle#abort()}).
 */
public final class BackfillJob {

  private BackfillJob() {}

  /** The default fold-blocks cadence between progress publishes (a from-genesis fold is long). */
  public static final long DEFAULT_PROGRESS_EVERY_BLOCKS = 250_000L;

  /**
   * The recipe for one backfill.
   *
   * @param name the job name (the {@code sentry.backfill_progress} key together with {@code
   *     network})
   * @param network the network tag (may be empty)
   * @param reader the settled block store to re-fold (borrowed from the caller)
   * @param decoder how to decode each stored block ({@link ImmutableDbBackfill#cardano()} in prod)
   * @param resumeAfter fold only blocks after this point (nullable = from the start)
   * @param upToInclusive fold only through this point (nullable = through the settled tip)
   * @param foldSink the projection: called for each decoded block, writing into the shadow output
   * @param finishShadow optional hook run <em>after</em> the fold and <em>before</em> the swap
   *     (e.g. serialise an accumulated projection bundle into the shadow dir); nullable
   * @param target the shadow + atomic-swap target
   * @param progress where to publish status (nullable = discard)
   * @param progressEveryBlocks publish cadence in folded blocks ({@code <=0} → the default)
   * @param commitOnEmpty when false (the safe default), a fold that produces zero blocks aborts
   *     rather than swapping an empty index over a populated live one
   */
  public record Spec(
      String name,
      String network,
      SettledBlockReader reader,
      ImmutableDbBackfill.BlockDecoder decoder,
      IndexPoint resumeAfter,
      IndexPoint upToInclusive,
      Consumer<IngestBlock> foldSink,
      Runnable finishShadow,
      BackfillTarget target,
      BackfillProgressSink progress,
      long progressEveryBlocks,
      boolean commitOnEmpty) {

    public Spec {
      Objects.requireNonNull(name, "name");
      Objects.requireNonNull(reader, "reader");
      Objects.requireNonNull(decoder, "decoder");
      Objects.requireNonNull(foldSink, "foldSink");
      Objects.requireNonNull(target, "target");
      if (network == null) {
        network = "";
      }
      if (progress == null) {
        progress = BackfillProgressSink.noop();
      }
      if (progressEveryBlocks <= 0) {
        progressEveryBlocks = DEFAULT_PROGRESS_EVERY_BLOCKS;
      }
    }
  }

  /** The outcome of a backfill. {@code error} is present only for {@link BackfillState#FAILED}. */
  public record Result(
      BackfillState state, long blocksFolded, long tipBlock, Optional<Throwable> error) {
    public Result {
      Objects.requireNonNull(state, "state");
      Objects.requireNonNull(error, "error");
    }
  }

  /** A running backfill: query its progress, request an abort, or await its result. */
  public static final class Handle {
    private final AtomicBoolean aborted;
    private final AtomicReference<BackfillProgress> progress;
    private final CompletableFuture<Result> result;

    private Handle(
        AtomicBoolean aborted,
        AtomicReference<BackfillProgress> progress,
        CompletableFuture<Result> result) {
      this.aborted = aborted;
      this.progress = progress;
      this.result = result;
    }

    /** The latest progress snapshot (never null once started). */
    public BackfillProgress progress() {
      return progress.get();
    }

    /** Request an abort; the fold stops at the next block and the shadow is discarded. */
    public void abort() {
      aborted.set(true);
    }

    /** Block until the backfill finishes and return its result. */
    public Result await() {
      return result.join();
    }
  }

  /**
   * Run the backfill on the calling thread, returning when the swap (or abort) is done. The caller
   * retains ownership of {@link Spec#reader()}.
   */
  public static Result run(Spec spec) {
    AtomicReference<BackfillProgress> progress = new AtomicReference<>(initial(spec));
    return execute(spec, new AtomicBoolean(false), progress);
  }

  /**
   * Start the backfill on a virtual thread; the {@link Handle} exposes progress + abort + await.
   * The caller retains ownership of {@link Spec#reader()} and must keep it open through {@link
   * Handle#await()}.
   */
  public static Handle start(Spec spec) {
    AtomicBoolean aborted = new AtomicBoolean(false);
    AtomicReference<BackfillProgress> progress = new AtomicReference<>(initial(spec));
    CompletableFuture<Result> result = new CompletableFuture<>();
    Thread.ofVirtual()
        .name("backfill-" + spec.name())
        .start(
            () -> {
              try {
                result.complete(execute(spec, aborted, progress));
              } catch (Throwable t) { // execute is total, but never leak the worker's failure
                result.completeExceptionally(t);
              }
            });
    return new Handle(aborted, progress, result);
  }

  // ── internals ──────────────────────────────────────────────────────────────────────────────

  /** Signals a cooperative abort out of the fold loop (checked per block in the wrapping sink). */
  private static final class AbortSignal extends RuntimeException {
    AbortSignal() {
      super(null, null, false, false); // no message, no stack — it is control flow, not an error
    }
  }

  private static BackfillProgress initial(Spec spec) {
    long now = Instant.now().getEpochSecond();
    return BackfillProgress.compute(
        spec.name(), spec.network(), BackfillState.PENDING, 0, 0, 0, 0.0, "", now, now);
  }

  private static Result execute(
      Spec spec, AtomicBoolean aborted, AtomicReference<BackfillProgress> progressRef) {
    long startedAt = Instant.now().getEpochSecond();
    long startNanos = System.nanoTime();

    Optional<SettledBlockReader.Block> tip = spec.reader().tip();
    long tipNo = tip.map(SettledBlockReader.Block::blockNumber).orElse(-1L);
    long total = tip.isEmpty() ? 0L : spec.reader().size();
    long firstNo = tip.isEmpty() ? 0L : tipNo - spec.reader().size() + 1;

    long[] folded = {0};
    long[] scanPos = {0}; // last folded block's position within the range (1-based)

    Consumer<IngestBlock> wrapped =
        block -> {
          if (aborted.get()) {
            throw new AbortSignal();
          }
          spec.foldSink().accept(block);
          folded[0]++;
          scanPos[0] = block.blockNo() - firstNo + 1;
          if (folded[0] % spec.progressEveryBlocks() == 0) {
            publish(
                spec,
                progressRef,
                BackfillState.RUNNING,
                scanPos[0],
                total,
                Math.max(tipNo, 0),
                elapsed(startNanos),
                "",
                startedAt);
          }
        };

    publish(
        spec, progressRef, BackfillState.RUNNING, 0, total, Math.max(tipNo, 0), 0.0, "", startedAt);

    try {
      spec.target().beginShadow();
      long applied =
          ImmutableDbBackfill.run(
              spec.reader(), wrapped, spec.decoder(), spec.resumeAfter(), spec.upToInclusive());
      if (spec.finishShadow() != null) {
        spec.finishShadow().run();
      }

      if (applied == 0 && !spec.commitOnEmpty()) {
        // Safety: never swap an empty shadow over a populated live index (it would wipe it).
        spec.target().abort();
        publish(
            spec,
            progressRef,
            BackfillState.ABORTED,
            0,
            total,
            Math.max(tipNo, 0),
            elapsed(startNanos),
            "no blocks folded",
            startedAt);
        return new Result(BackfillState.ABORTED, 0, tipNo, Optional.empty());
      }

      publish(
          spec,
          progressRef,
          BackfillState.SWAPPING,
          scanPos[0],
          total,
          Math.max(tipNo, 0),
          elapsed(startNanos),
          "swapping",
          startedAt);
      spec.target().commit();
      publish(
          spec,
          progressRef,
          BackfillState.DONE,
          scanPos[0],
          total,
          Math.max(tipNo, 0),
          elapsed(startNanos),
          "",
          startedAt);
      return new Result(BackfillState.DONE, applied, tipNo, Optional.empty());
    } catch (AbortSignal a) {
      safeAbort(spec.target());
      publish(
          spec,
          progressRef,
          BackfillState.ABORTED,
          scanPos[0],
          total,
          Math.max(tipNo, 0),
          elapsed(startNanos),
          "aborted",
          startedAt);
      return new Result(BackfillState.ABORTED, folded[0], tipNo, Optional.empty());
    } catch (RuntimeException e) {
      RuntimeException failure = e;
      try {
        spec.target().abort();
      } catch (RuntimeException suppressed) {
        failure.addSuppressed(suppressed);
      }
      publish(
          spec,
          progressRef,
          BackfillState.FAILED,
          scanPos[0],
          total,
          Math.max(tipNo, 0),
          elapsed(startNanos),
          String.valueOf(e.getMessage()),
          startedAt);
      return new Result(BackfillState.FAILED, folded[0], tipNo, Optional.of(failure));
    }
  }

  private static void safeAbort(BackfillTarget target) {
    try {
      target.abort();
    } catch (RuntimeException ignored) {
      // An abort-on-abort failure must not mask the abort outcome; live is still untouched.
    }
  }

  private static double elapsed(long startNanos) {
    return (System.nanoTime() - startNanos) / 1e9;
  }

  private static void publish(
      Spec spec,
      AtomicReference<BackfillProgress> ref,
      BackfillState state,
      long blocksDone,
      long total,
      long tipBlock,
      double elapsedSeconds,
      String detail,
      long startedAt) {
    BackfillProgress p =
        BackfillProgress.compute(
            spec.name(),
            spec.network(),
            state,
            blocksDone,
            total,
            tipBlock,
            elapsedSeconds,
            detail,
            startedAt,
            Instant.now().getEpochSecond());
    ref.set(p);
    spec.progress().publish(p);
  }
}
