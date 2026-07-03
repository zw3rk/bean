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
package com.zw3rk.bean.index;

import com.zw3rk.bean.index.backend.ProjectionSnapshot;
import com.zw3rk.bean.index.ingest.ChainEvent;
import com.zw3rk.bean.index.ingest.ChainSyncFollower;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * The <b>relay stage</b> of the accounting bootstrap catch-up (task&nbsp;#28) — the second half of
 * {@link AccountingBootstrapCatchup}. On the production {@code --backend=rocksdb} units the settled
 * block store ({@link com.zw3rk.bean.storage.ImmutableDb}) is a periodically-refreshed static
 * store, so its tip {@code T_imm} lags the persisted index tip {@code T_idx} (observed ~5 epochs).
 * Stage&nbsp;1 folds the settled store into the accounting projection, reaching only {@code T_imm};
 * the gap blocks {@code (T_imm, T_idx]} are persisted <em>nowhere</em> ({@code RocksDbIndex} stores
 * only derived match data, the in-memory tip block store is empty at startup), so this stage
 * <b>re-fetches them from the relay</b> and folds them, then checkpoints at {@code T_idx}.
 *
 * <p><b>Reuse, not reinvention.</b> The block source is the very {@link
 * ChainSyncFollower.BlockSource} seam the live follow uses — {@link
 * com.zw3rk.bean.index.ingest.N2nBlockSource} in production (which now carries the block
 * issuer the reward calc needs, the same pool id {@code MultiEraBlockDecoder.allEras()} computes
 * for the recent all-Conway gap). We drive it from {@code T_imm} (the accounting's current tip, the
 * intersect point) and fold every {@link ChainEvent} into {@code accounting} in order, <b>stopping
 * the moment the projection reaches {@code T_idx}</b>: the live follow that starts afterwards
 * resumes from {@code T_idx} through the same intersect, so the gap is fetched exactly once with no
 * double-apply (the projection's {@code apply} throws on a non-monotonic block).
 *
 * <p><b>Consistency gate.</b> A checkpoint is written <em>only</em> when the projection actually
 * reaches {@code T_idx} (its tip equals the persisted index tip). The restart path re-derives the
 * incremental UTxO stake from the index-tip UTxO ({@code IncrementalStakeRebuild}) and only
 * restores a checkpoint whose tip matches the index tip, so a checkpoint at any other tip would be
 * rejected and re-folded — pointless. If the fetch cannot complete (no relay configured, a
 * peer/transport error, an intersect-not-found, the relay chain diverged from {@code T_idx}, or a
 * lagging relay stalled past the idle timeout — BUG-2), the projection is left where the fold got
 * to and <b>no checkpoint is written</b>: exactly the pre-task behaviour (accounting serves as-of
 * {@code T_imm}, re-folded from genesis next start). The caller then marks the projection degraded
 * so the live follow cannot silently fold across the remaining gap (BUG-1).
 *
 * <p><b>Cost.</b> The fetch is a one-time network cost, amortized by the checkpoint: once it
 * reaches {@code T_idx} and checkpoints, the next restart restores instantly and the fold never
 * recurs while the persisted tip keeps pace. A wildly stale settled store makes the gap — and this
 * fetch — large; a normal ~5-epoch lag is a small, bounded fetch.
 */
public final class AccountingRelayCatchup {

  private AccountingRelayCatchup() {}

  /** Why the bounded relay fetch stopped (for logging; only {@link #REACHED_TIP} checkpoints). */
  public enum Outcome {
    /** The projection reached {@code T_idx}: the gap is closed and a checkpoint is written. */
    REACHED_TIP,
    /** The relay had no more blocks before {@code T_idx} (short batch / caught the relay's tip). */
    INCOMPLETE,
    /** The peer did not have {@code T_imm} (an intersect-not-found / origin fallback). */
    INTERSECT_NOT_FOUND,
    /** The relay chain rolled back below the folded floor / to origin — cannot continue safely. */
    ROLLED_BACK_BELOW_FLOOR,
    /**
     * The relay chain diverged: it delivered a block past {@code T_idx} without ever matching it.
     */
    DIVERGED,
    /** A peer / transport error interrupted the fetch. */
    PEER_ERROR,
    /**
     * The fetch was idle at the relay's tip past the configured deadline (BUG-2): a lagging / stuck
     * relay whose tip is at or behind {@code T_idx} cannot advance us, so the fetch is abandoned
     * rather than wedge startup. Treated as landed-short — no checkpoint.
     */
    TIMED_OUT,
  }

  /**
   * Whether a non-{@link Outcome#REACHED_TIP} catch-up outcome is a <b>near-tip divergence the live
   * follow can reconcile</b> (task&nbsp;#60) — so the caller should {@link
   * LedgerAccountingProjection#handOffToLiveFollow() hand off} instead of {@link
   * LedgerAccountingProjection#markDegraded degrading}.
   *
   * <p>Two outcomes qualify: {@link Outcome#DIVERGED} (the relay's chain forked from the persisted
   * index tip — by construction the fold reached the tip's slot region before it saw a block past
   * the index tip) and {@link Outcome#INCOMPLETE} (the relay's stream ended short of the index
   * tip). Both are handed off <em>only</em> when the projection's tip sits within the reconcilable
   * window of the index tip — at or below it by no more than {@code rollbackWindow} slots — because
   * the live follow reconciles a reorg only within its bounded {@link
   * LedgerAccountingProjection#rollbackTo} journal ({@code < k}). A divergence / short landing far
   * below the tip is <b>not</b> recoverable this way and must degrade honestly.
   *
   * <p>The terminal outcomes ({@link Outcome#INTERSECT_NOT_FOUND}, {@link
   * Outcome#ROLLED_BACK_BELOW_FLOOR}, {@link Outcome#TIMED_OUT}, {@link Outcome#PEER_ERROR}) and
   * {@link Outcome#REACHED_TIP} never qualify: the first four leave the projection far short / in
   * an unrecoverable state, and {@code REACHED_TIP} needs no hand-off (the gap is already closed).
   *
   * <p>Pure and side-effect-free, so it is unit-tested directly.
   *
   * @param outcome the relay catch-up outcome
   * @param accountingTip the projection's current tip after the catch-up (empty ⇒ never
   *     recoverable)
   * @param indexTip the persisted index tip the projection must converge to
   * @param rollbackWindow the reconcilable window in slots (the projection's {@code
   *     maxRollbackDepth}); the projection tip must be at/below the index tip by at most this many
   *     slots
   */
  public static boolean recoverableViaLiveFollow(
      Outcome outcome,
      Optional<IndexPoint> accountingTip,
      IndexPoint indexTip,
      int rollbackWindow) {
    Objects.requireNonNull(outcome, "outcome");
    Objects.requireNonNull(indexTip, "indexTip");
    if (outcome != Outcome.DIVERGED && outcome != Outcome.INCOMPLETE) {
      return false;
    }
    if (accountingTip.isEmpty()) {
      return false;
    }
    // The fold never runs past the index tip (it throws DIVERGED before applying a block >
    // indexTip),
    // so the projection tip is at or below the index tip by slot. It is recoverable only when that
    // residual gap is within the live follow's bounded rollback window (a genuine tip reorg), not a
    // deep divergence the follow's journal cannot reconcile.
    long behind = indexTip.slot() - accountingTip.get().slot();
    return behind >= 0 && behind <= rollbackWindow;
  }

  /** The outcome of a relay catch-up: blocks folded, why it stopped, and any checkpoint written. */
  public record Result(long folded, Outcome outcome, Optional<ProjectionSnapshot> checkpoint) {
    public Result {
      Objects.requireNonNull(outcome, "outcome");
      Objects.requireNonNull(checkpoint, "checkpoint");
    }

    /** Whether the projection reached the index tip (the gap is fully closed). */
    public boolean reachedTip() {
      return outcome == Outcome.REACHED_TIP;
    }
  }

  /**
   * How hard to retry the gap fetch across mid-fetch connection drops (task&nbsp;#34). In
   * production the relay drops the long block-fetch connection well before the gap is closed
   * (observed: {@code MuxException: mux channel closed} after ~433 of ~26K gap blocks). A single
   * {@code stream()} call therefore lands short and the projection was left degraded forever; this
   * policy instead <b>reconnects and resumes from the last-folded tip</b> (each fresh {@code
   * stream()} opens a new connection) until the gap closes or the bound is spent.
   *
   * @param maxAttempts total {@code stream()} invocations, {@code ≥ 1} ({@code 1} = no retry, the
   *     legacy single-shot behaviour)
   * @param idleTimeout the per-attempt idle deadline handed to the watchdog (task&nbsp;#28): a
   *     single {@code stream()} that delivers nothing for this long is abandoned as {@link
   *     Outcome#TIMED_OUT}. {@link Duration#ZERO} runs each attempt inline with no watchdog.
   * @param backoff a short pause between a drop and the reconnect, so a flapping relay is not
   *     hammered; {@link Duration#ZERO} reconnects immediately (tests use zero for determinism)
   * @param deadline an overall wall-clock bound across all attempts; once exceeded no further
   *     reconnect is made. {@link Duration#ZERO} disables it, leaving {@code maxAttempts} the sole
   *     bound.
   */
  public record RetryPolicy(
      int maxAttempts, Duration idleTimeout, Duration backoff, Duration deadline) {
    public RetryPolicy {
      if (maxAttempts < 1) {
        throw new IllegalArgumentException("maxAttempts must be >= 1: " + maxAttempts);
      }
      Objects.requireNonNull(idleTimeout, "idleTimeout");
      Objects.requireNonNull(backoff, "backoff");
      Objects.requireNonNull(deadline, "deadline");
    }

    /** The legacy single-attempt policy: one {@code stream()} call, no watchdog, no reconnect. */
    public static final RetryPolicy ONCE =
        new RetryPolicy(1, Duration.ZERO, Duration.ZERO, Duration.ZERO);

    /** A single attempt bounded only by an idle {@code timeout} (task&nbsp;#28, no reconnect). */
    static RetryPolicy singleAttempt(Duration idleTimeout) {
      return new RetryPolicy(
          1, idleTimeout == null ? Duration.ZERO : idleTimeout, Duration.ZERO, Duration.ZERO);
    }
  }

  /**
   * Fetch the gap {@code (accounting.tip(), indexTip]} from {@code source} and fold it into {@code
   * accounting}, stopping the instant the projection reaches {@code indexTip}; then — if it reached
   * {@code indexTip} and {@code checkpointDir} is non-null — checkpoint the settled accounting
   * state there.
   *
   * <p>Preconditions (the caller, {@link BeanIndexMain}, enforces them): {@code accounting} is
   * seeded and already has a tip {@code T_imm} (from stage&nbsp;1's settled-store fold), and {@code
   * T_imm < indexTip}. When they do not hold this returns an {@link Outcome#INCOMPLETE} no-op.
   *
   * @param accounting the projection at {@code T_imm} to carry forward to {@code indexTip}
   *     (mutated)
   * @param indexTip the persisted index tip {@code T_idx} to reach (fold no further)
   * @param source the relay block source (the live-follow N2N seam), driven from {@code T_imm}
   * @param checkpointDir the projections dir to checkpoint into on success, or {@code null} to skip
   */
  public static Result run(
      LedgerAccountingProjection accounting,
      IndexPoint indexTip,
      ChainSyncFollower.BlockSource source,
      Path checkpointDir)
      throws IOException {
    return run(accounting, indexTip, source, checkpointDir, RetryPolicy.ONCE);
  }

  /**
   * As {@link #run(LedgerAccountingProjection, IndexPoint, ChainSyncFollower.BlockSource, Path)}
   * but bounded by an <b>idle {@code timeout}</b> (BUG-2): the fetch runs on a worker thread and,
   * if the relay delivers no event for {@code timeout} (it is at or behind {@code T_idx} and stuck
   * at its own tip), the fetch is abandoned and the outcome is {@link Outcome#TIMED_OUT} — landed
   * short, no checkpoint — so a lagging relay cannot wedge the synchronous, pre-server startup. A
   * {@code null} / zero / negative {@code timeout} disables the watchdog and runs the fetch inline
   * (unchanged). The deadline is <em>idle-based</em>: any delivered event resets it, so a
   * large-but-advancing gap fetch is never aborted mid-progress. Single attempt (no reconnect).
   */
  public static Result run(
      LedgerAccountingProjection accounting,
      IndexPoint indexTip,
      ChainSyncFollower.BlockSource source,
      Path checkpointDir,
      Duration timeout)
      throws IOException {
    return run(accounting, indexTip, source, checkpointDir, RetryPolicy.singleAttempt(timeout));
  }

  /**
   * As the idle-{@code timeout} overload but with <b>retry/resume across mid-fetch connection
   * drops</b> (task&nbsp;#34). The gap fetch runs in a loop: each iteration opens a fresh {@code
   * stream()} from the <em>last-successfully-folded tip</em> (the projection's own tip, which
   * advances as blocks fold), so a reconnect resumes exactly where the drop left off — no block is
   * re-applied (the intersection block is skipped by the fold; the projection throws on a
   * non-monotonic apply) nor skipped. A drop ({@link Outcome#PEER_ERROR} — a {@code MuxException} /
   * transport error) or a stream that ended short ({@link Outcome#INCOMPLETE}) triggers a
   * reconnect, bounded by {@link RetryPolicy#maxAttempts()} and the overall {@link
   * RetryPolicy#deadline()}. Reaching the index tip checkpoints (not degraded); exhausting the
   * bound leaves the projection short so the caller degrades honestly, exactly as before the retry.
   * The chain-state outcomes ({@link Outcome#INTERSECT_NOT_FOUND} / {@link Outcome#DIVERGED} /
   * {@link Outcome#ROLLED_BACK_BELOW_FLOOR}) and {@link Outcome#TIMED_OUT} are terminal — a
   * reconnect cannot fix them.
   */
  public static Result run(
      LedgerAccountingProjection accounting,
      IndexPoint indexTip,
      ChainSyncFollower.BlockSource source,
      Path checkpointDir,
      RetryPolicy policy)
      throws IOException {
    // Back-compat default (pre-#73): a snapshot-style checkpoint (incremental stake re-derived).
    return run(accounting, indexTip, source, checkpointDir, policy, false);
  }

  /**
   * As {@link #run(LedgerAccountingProjection, IndexPoint, ChainSyncFollower.BlockSource, Path,
   * RetryPolicy)} but with an explicit {@code captureCompleteStake} (task&nbsp;#73): on {@link
   * Outcome#REACHED_TIP} the checkpoint carries the FULL from-genesis state (complete incremental
   * stake + accumulators) when {@code true}, else the σ/pots-only snapshot-style checkpoint.
   */
  public static Result run(
      LedgerAccountingProjection accounting,
      IndexPoint indexTip,
      ChainSyncFollower.BlockSource source,
      Path checkpointDir,
      RetryPolicy policy,
      boolean captureCompleteStake)
      throws IOException {
    Objects.requireNonNull(accounting, "accounting");
    Objects.requireNonNull(indexTip, "indexTip");
    Objects.requireNonNull(source, "source");
    Objects.requireNonNull(policy, "policy");
    Optional<IndexPoint> start = accounting.tip();
    // No tip to resume from, or already at/after the index tip ⇒ nothing to fetch (the caller only
    // invokes us in the gap case, but be defensive: a from-genesis gap fetch is never our job).
    if (start.isEmpty() || start.get().compareTo(indexTip) >= 0) {
      return new Result(0L, Outcome.INCOMPLETE, Optional.empty());
    }

    long totalApplied = 0L;
    Outcome outcome = Outcome.INCOMPLETE;
    long deadlineNanos =
        policy.deadline().isZero()
            ? Long.MAX_VALUE
            : System.nanoTime() + policy.deadline().toNanos();
    for (int attempt = 1; ; attempt++) {
      // Resume from the last-folded tip: a fresh stream() intersects there, so a reconnect neither
      // re-applies nor skips a block across the drop. On the very first attempt this is T_imm.
      IndexPoint floor = accounting.tip().orElse(start.get());
      Fold fold = new Fold(accounting, indexTip, floor);
      outcome = driveWithTimeout(source, floor, fold, policy.idleTimeout());
      totalApplied += fold.applied();

      // Reached the index tip exactly — done. Not on a TIMED_OUT: its abandoned worker may still be
      // unwinding, so we do not trust a tip it might yet touch (a timed-out fetch landed short).
      if (outcome != Outcome.TIMED_OUT && accounting.tip().map(indexTip::equals).orElse(false)) {
        outcome = Outcome.REACHED_TIP;
        break;
      }
      // Only a mid-fetch drop (PEER_ERROR / MuxException) or a stream that ended short of the tip
      // (INCOMPLETE) is retryable — reconnect and resume. The chain-state outcomes and TIMED_OUT
      // are
      // terminal; a reconnect cannot advance past them.
      boolean retryable = outcome == Outcome.PEER_ERROR || outcome == Outcome.INCOMPLETE;
      if (!retryable || attempt >= policy.maxAttempts() || System.nanoTime() >= deadlineNanos) {
        break;
      }
      // Force-close the dropped/short connection before reconnecting so no worker lingers (task
      // #42), then back off briefly so a flapping relay is not hammered.
      closeQuietly(source);
      sleepBackoff(policy.backoff());
      System.out.println(
          "[bean-index] accounting relay catch-up: connection ended (outcome="
              + outcome
              + ", "
              + totalApplied
              + " gap blocks folded so far); reconnecting to resume from "
              + accounting.tip().map(Object::toString).orElse("T_imm")
              + " (attempt "
              + (attempt + 1)
              + "/"
              + policy.maxAttempts()
              + ") …");
    }

    // Consistency gate: checkpoint ONLY when the projection sits exactly at the index tip, since
    // the
    // restart path re-derives incremental stake from the index-tip UTxO and only accepts a
    // tip-matching checkpoint. Any other tip ⇒ no checkpoint (fall back to re-fold next start). On
    // a
    // TIMED_OUT the abandoned worker may still be unwinding — do NOT read its tip to decide; a
    // timed-out fetch landed short by definition, so it never checkpoints.
    boolean reached =
        outcome != Outcome.TIMED_OUT && accounting.tip().map(indexTip::equals).orElse(false);
    Optional<ProjectionSnapshot> checkpoint = Optional.empty();
    if (reached) {
      outcome = Outcome.REACHED_TIP;
      if (checkpointDir != null) {
        checkpoint =
            Optional.of(
                AccountingCheckpointWriter.write(
                    checkpointDir, indexTip, accounting, captureCompleteStake));
      }
    }
    return new Result(totalApplied, outcome, checkpoint);
  }

  /**
   * Drive the push source into the fold, bounded by an idle {@code timeout}. Without a timeout (or
   * a non-positive one) the stream runs inline on the caller's thread (the unchanged path). With
   * one, the stream runs on a virtual worker thread and this method polls the fold's last-progress
   * clock; when the relay has been idle past the deadline it signals the fold to stop, interrupts
   * the (blocking) worker, and returns {@link Outcome#TIMED_OUT} without waiting for the worker to
   * unwind — so a relay stuck in a blocking read cannot wedge startup.
   */
  private static Outcome driveWithTimeout(
      ChainSyncFollower.BlockSource source, IndexPoint resumeFloor, Fold fold, Duration timeout) {
    if (timeout == null || timeout.isZero() || timeout.isNegative()) {
      return driveOnce(source, resumeFloor, fold);
    }
    AtomicReference<Outcome> outcome = new AtomicReference<>();
    Thread worker =
        Thread.ofVirtual()
            .name("accounting-relay-catchup")
            .start(() -> outcome.set(driveOnce(source, resumeFloor, fold)));
    long idleNanos = timeout.toNanos();
    long pollMillis = Math.max(1L, Math.min(250L, timeout.toMillis()));
    try {
      while (true) {
        if (worker.join(Duration.ofMillis(pollMillis))) {
          return outcome.get(); // the fetch finished on its own (join establishes happens-before)
        }
        if (System.nanoTime() - fold.lastProgressNanos() >= idleNanos) {
          fold.abort(); // stop the fold if the stream ever wakes …
          worker.interrupt(); // … best-effort unblock a blocking read via interrupt …
          closeQuietly(
              source); // … and force-close the connection so the read throws now (task #42)
          return Outcome.TIMED_OUT;
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      fold.abort();
      worker.interrupt();
      closeQuietly(source); // unwind the abandoned worker promptly (task #42)
      return Outcome.TIMED_OUT;
    }
  }

  /**
   * Force-close the block source's connection (task&nbsp;#42) so a worker blocked in a network read
   * unwinds promptly rather than lingering until the socket errors — which, across repeated
   * catch-ups / retries, would leak worker threads and connections. Best-effort and idempotent (a
   * connectionless source no-ops); an error closing is logged, never propagated.
   */
  private static void closeQuietly(ChainSyncFollower.BlockSource source) {
    try {
      source.close();
    } catch (RuntimeException e) {
      System.err.println(
          "[bean-index] accounting relay catch-up: error closing block source: " + e);
    }
  }

  /**
   * Sleep {@code backoff} between a drop and a reconnect; a zero/negative/null backoff is a no-op.
   */
  private static void sleepBackoff(Duration backoff) {
    if (backoff == null || backoff.isZero() || backoff.isNegative()) {
      return;
    }
    try {
      Thread.sleep(backoff.toMillis());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * Run the push source into the fold once, mapping its termination to an {@link Outcome}. A push
   * source streams until it runs dry or the fold throws {@link StopFetch} (the standard bounded
   * consumption of a live block source).
   */
  private static Outcome driveOnce(
      ChainSyncFollower.BlockSource source, IndexPoint resumeFloor, Fold fold) {
    try {
      source.stream(Optional.of(resumeFloor), fold);
      // The stream ended on its own without us reaching the tip: it caught the relay's own tip or
      // delivered a short batch. Not an error — just incomplete.
      return Outcome.INCOMPLETE;
    } catch (StopFetch stop) {
      return stop.outcome;
    } catch (Exception e) {
      // A peer / transport error mid-fetch: fall back cleanly (no checkpoint) — the settled-store
      // fold + this partial fetch are re-run next start (which re-folds from genesis anyway).
      System.err.println(
          "[bean-index] accounting relay catch-up error (serving as-of " + resumeFloor + "): " + e);
      return Outcome.PEER_ERROR;
    }
  }

  /**
   * The per-event fold sink: applies each rolled-forward gap block, maps rollbacks through, and
   * throws {@link StopFetch} to end the stream at the tip (or to abort). Thread-confined to the
   * single catch-up thread (the projection fold is not concurrent).
   */
  private static final class Fold implements Consumer<ChainEvent> {
    private final LedgerAccountingProjection accounting;
    private final IndexPoint indexTip;
    private final IndexPoint resumeFloor;
    // volatile: on the timeout path the fold runs on a worker thread while the caller reads these.
    private volatile long applied;
    private boolean rolledBack;
    private volatile boolean aborted; // set by the watchdog to stop the stream (BUG-2)
    // The last time the relay delivered an event — the idle clock the watchdog polls. Seeded at
    // construction so a relay that delivers NOTHING (stuck at its tip ≤ T_idx) times out from now.
    private volatile long lastProgressNanos = System.nanoTime();

    Fold(LedgerAccountingProjection accounting, IndexPoint indexTip, IndexPoint resumeFloor) {
      this.accounting = accounting;
      this.indexTip = indexTip;
      this.resumeFloor = resumeFloor;
    }

    long applied() {
      return applied;
    }

    long lastProgressNanos() {
      return lastProgressNanos;
    }

    void abort() {
      aborted = true;
    }

    @Override
    public void accept(ChainEvent event) {
      if (aborted) {
        throw new StopFetch(Outcome.TIMED_OUT); // the watchdog asked us to stop
      }
      lastProgressNanos = System.nanoTime(); // a delivered event ⇒ the relay is not idle at its tip
      switch (event) {
        case ChainEvent.RollForward f -> {
          IndexPoint p = f.block().point();
          // The very first delivery is before our resume floor with no rollback in between ⇒ the
          // peer did not have T_imm and is streaming from earlier (an intersect-not-found origin
          // fallback). Abort now rather than skip the whole chain up to T_imm.
          if (applied == 0 && !rolledBack && p.compareTo(resumeFloor) < 0) {
            throw new StopFetch(Outcome.INTERSECT_NOT_FOUND);
          }
          // Already folded (the leading intersection block, or a re-delivery): skip, keep
          // streaming.
          if (accounting.tip().map(t -> p.compareTo(t) <= 0).orElse(false)) {
            return;
          }
          // Past the index tip without ever matching it ⇒ the relay chain diverged from the
          // persisted index tip (a reorg dropped it). Stop; the checkpoint gate will decline.
          if (p.compareTo(indexTip) > 0) {
            throw new StopFetch(Outcome.DIVERGED);
          }
          accounting.apply(f.block()); // throws on a non-monotonic block (defensive; guarded above)
          applied++;
          if (accounting.tip().map(indexTip::equals).orElse(false)) {
            throw new StopFetch(Outcome.REACHED_TIP); // reached T_idx exactly — done
          }
        }
        case ChainEvent.RollBackward b -> {
          // A reorg below the settled-store floor cannot be applied to the projection (the folded
          // prefix is gone); abort rather than corrupt it.
          if (b.target().compareTo(resumeFloor) < 0) {
            throw new StopFetch(Outcome.ROLLED_BACK_BELOW_FLOOR);
          }
          accounting.rollbackTo(b.target());
          rolledBack = true;
        }
        case ChainEvent.RollBackwardToOrigin ignored ->
            throw new StopFetch(Outcome.ROLLED_BACK_BELOW_FLOOR); // below the seed — abort
      }
    }
  }

  /** Control-flow signal to end the bounded push-stream (not an error path). */
  private static final class StopFetch extends RuntimeException {
    private final transient Outcome outcome;

    StopFetch(Outcome outcome) {
      super(null, null, false, false); // no message/stacktrace: pure control flow
      this.outcome = outcome;
    }
  }
}
