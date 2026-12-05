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
package com.zw3rk.bean.node;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import com.zw3rk.bean.consensus.utxo.UtxoBlockDiff;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.sync.SyncTimers;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ForkJoinPool;
import java.util.function.Function;

/**
 * The <b>CPU-bound</b> boot-time settled-chain replay — the parallel counterpart of the serial
 * {@link SettledSinkReplay} (fast-restart RCA parts 1/2; this is <b>part 3</b>,
 * lode/research/consensus/fast-restart-rca.md). Same contract, same byte-identical result, but the
 * fold's dominant cost — the pure per-block CBOR decode + {@code Blake2b-256} tx-id hashing (done
 * redundantly across the composite's sinks) — is lifted off the single fold thread and spread across
 * a bounded worker pool, so a restart's local re-fold saturates the cores instead of pinning one.
 *
 * <p><b>The parallelism is decode, not order.</b> A UTxO/σ fold is chain-order dependent (block N+1
 * may spend block N's output; the σ mark/set/go snapshots freeze at epoch boundaries), so blocks are
 * <b>never reordered or applied concurrently</b>. Only the <em>pure precompute</em> of each block —
 * {@link BlockView#decode}, {@link ConwayShapedBody#of}, {@link UtxoBlockDiff#of} — runs in parallel;
 * these functions allocate fresh objects per block and touch no shared mutable state (the same
 * property that makes {@code MultiEraReplay}'s from-genesis parallel decode sound). The pool join
 * establishes a happens-before to the serial apply, which walks the precomputed batch in chain order
 * and feeds each block to {@link BlockSink#applyDecoded} — the sinks' existing idempotency, fold
 * cadence and epoch-boundary rotation are untouched, so the folded state matches the serial fold bit
 * for bit ({@code ParallelSettledReplayTest} pins the equivalence).
 *
 * <p><b>Why not shard the state (like the from-genesis {@code ShardedCoinUtxoMap})?</b> The
 * from-genesis fold shards a {@code (txId,ix)->coin} map because <em>its</em> per-block cost is the
 * map probe (remove input / put output), which shards cleanly by tx-id. The live UTxO sink's per-block
 * apply does <b>no map probe</b> — it records an immutable {@link com.zw3rk.bean.storage.LedgerHandle}
 * diff layer ({@code O(diff)}); the probes happen lazily at query time. So there is nothing to shard on
 * the live apply path; the reusable lever from the from-genesis machinery is its <em>other</em> half —
 * decode in parallel, fold in order — which is exactly what this driver does. (The σ incremental-stake
 * index is tx-id-shardable, but its {@code byCredential} aggregate + delegation/reward maps +
 * epoch-boundary rotation have cross-shard dependencies, so σ stays a serial in-order fold.)
 *
 * <p>Memory is bounded: at most {@link #BATCH_BLOCKS} blocks are in flight (read, decoded, applied)
 * at once, and the worker pool is capped at {@code cores − 2} (a decode saturating pool that still
 * leaves headroom for the serial apply thread + the JVM). A precompute that throws on a worker degrades
 * that one block to a serial re-decode (via {@link PreDecodedBlock#reDecode}), so a surprising block
 * never crashes the batch — it reproduces {@link SettledSinkReplay}'s per-block stop-on-failure.
 */
public final class ParallelSettledReplay {

  private static final System.Logger LOG = System.getLogger(ParallelSettledReplay.class.getName());

  /** Emit a progress line every this many folded blocks (a mainnet residue is ~10^3–10^4 blocks). */
  private static final long PROGRESS_EVERY = 20_000L;

  /**
   * Blocks read + decoded + applied per pass — the in-flight bound (a few MB of block bytes) that
   * keeps a long replay's heap flat while giving the parallel decode a full batch to saturate the
   * pool. Sized like {@code NodeFollower}'s fetch batching: large enough to amortise the per-batch
   * pool dispatch, small enough that one batch is a bounded working set.
   */
  private static final int BATCH_BLOCKS = 256;

  private ParallelSettledReplay() {}

  /**
   * The bounded decode parallelism: {@code cores − 2}, matching the workflow cap — a pool sized to
   * saturate the cores with pure decode work while reserving a thread for the serial apply and one
   * for the JVM/GC. Always at least 1 (a uni/dual-core box degrades to a serial decode, still correct).
   */
  static int decodeParallelism() {
    return Math.max(1, Runtime.getRuntime().availableProcessors() - 2);
  }

  /**
   * Fold every locally-stored block strictly above {@code resumeFrom} (in chain order) through
   * {@code sink}, at CPU-bound disk speed — the byte-identical, parallel-decode counterpart of
   * {@link SettledSinkReplay#rebuild}. Returns the number of blocks folded (0 when there is nothing
   * above {@code resumeFrom} — a fresh snapshot boot, or an already-caught-up / pure-relay sink).
   *
   * <p>Reads the local {@link ChainDb} in contiguous block-number order ({@link ChainDb#next} then
   * {@link ChainDb#atNumber}) into bounded batches; decodes each batch in parallel; applies each batch
   * serially in chain order via {@link BlockSink#applyDecoded}. Blocks up to and including {@code
   * resumeFrom} in chain order are skipped without decoding (an older snapshot's residue below the
   * current base is not re-folded), with the serial driver's filter ({@link
   * SettledSinkReplay#aboveResume}).
   *
   * @param chainDb the durable chain store (settled ImmutableDb + the — at boot, empty or reloaded —
   *     volatile fragment)
   * @param sink the composed core follow sink (UTxO → governance → enactors → σ tracker); MUST be the
   *     pre-observer sink so a historical-block replay emits no forge-adoption / announcement effects
   * @param resumeFrom the sink's current applied point — the snapshot the #157 fresh-fold reset to
   */
  public static long rebuild(ChainDb chainDb, BlockSink sink, LedgerPoint resumeFrom) {
    return rebuild(chainDb, sink, resumeFrom, SyncTimers.OFF);
  }

  /**
   * As above, with the replay's phases reported to {@code timers} (fast-sync plan W0, {@code
   * -Dcardano.bean.sync.timers}): the decode of each batch, and at the end the per-phase summary.
   * The fold is the same with timers on or off; off, a batch pays one flag test.
   */
  public static long rebuild(
      ChainDb chainDb, BlockSink sink, LedgerPoint resumeFrom, SyncTimers timers) {
    java.util.Objects.requireNonNull(timers, "timers (use SyncTimers.OFF)");
    if (chainDb == null || sink == null || resumeFrom == null) {
      return 0L;
    }
    long total = chainDb.size();
    if (total == 0) {
      return 0L; // a fresh snapshot boot with no prior settled chain; the follow fetches the residue
    }
    ForkJoinPool pool = new ForkJoinPool(decodeParallelism());
    long folded = 0L;
    boolean announced = false;
    long t0 = System.nanoTime();
    timers.replayStarted();
    // Restart-wedge repair (live 2026-12-01): read the pre-repair point before the walk; the
    // caller holds the adoption ordering lock across this whole replay, so no forge can
    // interleave a second jump between the rollback and the window fold.
    Optional<LedgerPoint> preRepair = sink.appliedPoint();
    boolean repaired = false;
    try {
      List<StoredBlock> batch = new ArrayList<>(BATCH_BLOCKS);
      Optional<StoredBlock> cursor = SettledSinkReplay.readOrStop(() -> chainDb.next(null), -1L);
      if (SettledSinkReplay.refusesGenesisSuffix(chainDb, resumeFrom, cursor)) {
        return 0L; // ZD66: never fold a front-pruned suffix onto the genesis seed
      }
      // Restart-wedge repair (live 2026-12-01): roll a jumped-ahead sink back before the walk.
      repaired = SettledSinkReplay.repairJumpedSink(sink, resumeFrom);
      boolean metResume = false; // the walk has passed resumeFrom itself
      while (cursor.isPresent()) {
        StoredBlock b = cursor.get();
        // next(null) yields the oldest block we hold; walk forward by contiguous block number to
        // the chain-store tip. Blocks up to and including resumeFrom are counted for the walk but
        // never decoded/applied (an older snapshot's residue), with SettledSinkReplay's filter: an
        // EBB's same-slot successor is above an EBB resume point.
        boolean above = SettledSinkReplay.aboveResume(b, resumeFrom, metResume);
        metResume = metResume || SettledSinkReplay.isResumePoint(b, resumeFrom);
        if (above) {
          if (!announced) {
            LOG.log(
                System.Logger.Level.INFO,
                String.format(
                    "↻ fast-restart (parallel): replaying the local settled chain [slot %d → tip]"
                        + " into the live UTxO/σ (up to %d block(s) on disk) across %d decode"
                        + " thread(s) — no network re-follow of the settled residue (#157"
                        + " fresh-fold, from disk)",
                    resumeFrom.slot(), total, decodeParallelism()));
            announced = true;
          }
          batch.add(b);
          if (batch.size() >= BATCH_BLOCKS) {
            BatchOutcome out = applyBatch(pool, sink, batch, timers);
            long before = folded;
            folded += out.applied();
            batch.clear();
            if (out.stopped()) { // a block failed to re-fold — the sink stopped forward of the snapshot
              long clean = reportStop(sink, folded);
              SettledSinkReplay.failShortfallIfBelow(sink, preRepair, repaired);
              return clean;
            }
            if (folded / PROGRESS_EVERY > before / PROGRESS_EVERY) {
              LOG.log(
                  System.Logger.Level.INFO,
                  String.format(
                      "↻ fast-restart (parallel): replayed %d local settled block(s) (at slot"
                          + " %d)…",
                      folded, b.slotNo()));
            }
          }
        }
        final long next = b.blockNo() + 1;
        // A settled record the store refuses (S-IMM-CRC content verification) ends the replay here
        // rather than aborting the boot — identical decision to the serial driver.
        cursor = SettledSinkReplay.readOrStop(() -> chainDb.atNumber(next), next);
      }
      if (!batch.isEmpty()) {
        BatchOutcome out = applyBatch(pool, sink, batch, timers);
        folded += out.applied();
        if (out.stopped()) {
          long clean = reportStop(sink, folded);
          SettledSinkReplay.failShortfallIfBelow(sink, preRepair, repaired);
          return clean;
        }
      }
    } finally {
      pool.shutdown();
      timers.replayEnded();
      SettledSinkReplay.logSummary("parallel", folded, System.nanoTime() - t0);
    }
    // A repaired walk that stopped below its pre-repair point made things worse: fail closed
    // instead of serving a silently wrong ledger (the follow would resume forward from there).
    SettledSinkReplay.failShortfallIfBelow(sink, preRepair, repaired);
    if (folded > 0) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "✓ fast-restart (parallel): advanced the live UTxO/σ by %d local settled block(s) to"
                  + " slot %s — the follow resumes at the tip, fetching only the volatile tail",
              folded,
              sink.appliedPoint().map(p -> Long.toString(p.slot())).orElse("<tip>")));
    }
    return folded;
  }

  /** The result of one batch: how many blocks folded cleanly, and whether a block stopped the fold. */
  private record BatchOutcome(long applied, boolean stopped) {}

  /**
   * Decode {@code batch} in parallel on {@code pool}, then apply the results serially in chain
   * order. A block that throws during apply stops the fold (the sink is left at the last good
   * point, like the serial driver's stop-on-failure); {@link BatchOutcome#applied} then counts only
   * the blocks that folded cleanly before it.
   */
  private static BatchOutcome applyBatch(
      ForkJoinPool pool, BlockSink sink, List<StoredBlock> batch, SyncTimers timers) {
    List<PreDecodedBlock> decoded =
        timers.enabled()
            ? decodeBatchTimed(pool, batch, timers)
            : decodeBatch(pool, batch, ParallelSettledReplay::predecode);
    long applied = 0;
    for (PreDecodedBlock pre : decoded) {
      try {
        sink.applyDecoded(pre);
        applied++;
      } catch (RuntimeException applyFailed) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "⚠ fast-restart (parallel): local replay stopped at slot %d after %d block(s) in"
                    + " this batch — the follow resumes forward from here: %s",
                pre.point().slot(), applied, applyFailed));
        return new BatchOutcome(applied, true);
      }
    }
    return new BatchOutcome(applied, false);
  }

  /**
   * The parallel decode pass: map each stored block to a {@link PreDecodedBlock} on {@code pool}.
   * The stream is ordered (from a {@link List}), so the result preserves chain order for the serial
   * apply. A block whose pure decode throws on a worker degrades to a re-decode carrier (the sink
   * re-decodes it serially and reproduces the exact serial error handling). If the whole pool
   * dispatch fails (interrupt / unexpected error), fall back to decoding the batch serially on this
   * thread — always correct, just unaccelerated.
   */
  private static List<PreDecodedBlock> decodeBatch(
      ForkJoinPool pool, List<StoredBlock> batch, Function<StoredBlock, PreDecodedBlock> decode) {
    try {
      return pool.submit(() -> batch.parallelStream().map(decode).toList()).get();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return batch.stream().map(decode).toList();
    } catch (ExecutionException e) {
      return batch.stream().map(decode).toList();
    }
  }

  /**
   * {@link #decodeBatch} under the sync timers: the wall time the replay thread waited for the
   * batch, and the CPU time and bytes of each block's decode on its worker. The same decode.
   */
  private static List<PreDecodedBlock> decodeBatchTimed(
      ForkJoinPool pool, List<StoredBlock> batch, SyncTimers timers) {
    SyncTimers.Span span = timers.begin();
    List<PreDecodedBlock> decoded =
        decodeBatch(pool, batch, b -> timers.decodeOnWorker(b, ParallelSettledReplay::predecode));
    timers.decodeEnded(span, batch.size());
    return decoded;
  }

  /**
   * Precompute one block's pure, shared decode — {@link BlockView}, the Conway-shaped
   * {@link ConwayBlockBody}, and the UTxO forward diff — off the fold thread. Pure and stateless (the
   * decode functions allocate fresh objects and touch no shared state), so it is safe on any worker.
   * A decode failure yields a {@link PreDecodedBlock#reDecode} carrier so the serial apply reproduces
   * the ordinary path's error handling rather than losing the block.
   */
  static PreDecodedBlock predecode(StoredBlock b) {
    LedgerPoint point = new LedgerPoint(b.slotNo(), b.hash());
    byte[] raw = b.body();
    try {
      BlockView view = BlockView.decode(raw);
      // Only Conway/Dijkstra bodies are ConwayShapedBody-decodable + carry a UTxO fold; a pre-Conway /
      // unknown-era block precomputes to a genuine no-op (null body/diff, but decoded=true).
      ConwayBlockBody body =
          (view.isConway() || view.isDijkstra()) ? ConwayShapedBody.of(view) : null;
      // The precompute cannot resolve a certified EB's closure here — those txs are in the
      // ebTxStore sidecar (keyed by announce slot + EB hash), not the block body, and reaching them
      // is the fold seam's job. So the diff is the RB's OWN net effect only, and the empty EB list
      // below means "unresolved", never "none": EbFoldingBlockSink.applyDecoded re-routes a
      // Leios-relevant block through the gating path so its closure is resolved, validated by Gate B
      // and folded, exactly as the serial SettledSinkReplay does.
      Map<UtxoKey, UtxoLookup> diff = body != null ? UtxoBlockDiff.of(body, List.of()) : null;
      return new PreDecodedBlock(point, raw, List.of(), true, view, body, diff);
    } catch (RuntimeException decodeFailed) {
      return PreDecodedBlock.reDecode(point, raw, List.of());
    }
  }

  /** Log the final tip after a stop-on-failure and return the clean-folded count. */
  private static long reportStop(BlockSink sink, long folded) {
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "✓ fast-restart (parallel): advanced the live UTxO/σ by %d local settled block(s) to"
                + " slot %s before stopping — the follow resumes forward from here",
            folded, sink.appliedPoint().map(p -> Long.toString(p.slot())).orElse("<tip>")));
    return folded;
  }
}
