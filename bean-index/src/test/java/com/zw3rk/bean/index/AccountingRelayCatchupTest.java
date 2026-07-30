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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.backend.AccountingCheckpointStore;
import com.zw3rk.bean.index.ingest.ChainEvent;
import com.zw3rk.bean.index.ingest.ChainSyncFollower;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The relay stage of the accounting catch-up ({@link AccountingRelayCatchup}, task #28): after the
 * settled-store fold reaches {@code T_imm} (which lags the persisted index tip {@code T_idx} on a
 * periodically-refreshed rocksdb store), fetch the gap {@code (T_imm, T_idx]} from the relay and
 * fold it, then checkpoint at {@code T_idx}. No real network — a <b>scripted {@link
 * ChainSyncFollower.BlockSource}</b> (the very seam the live follow uses; {@code N2nBlockSource} in
 * production) supplies the gap blocks.
 *
 * <p>A two-block synthetic chain places the provider at {@code T_imm}, then crosses one epoch
 * boundary at {@code T_idx}. The scripted relay allows the tests to verify fold counts, exact tip
 * and epoch advancement, checkpoint persistence, rollback handling, and fallback behavior without
 * a live peer.
 */
final class AccountingRelayCatchupTest {

  private static final long EPOCH = 100; // synthetic epoch length (slots)
  private static final byte[] POOL_A = filled(28, 0xAA);

  @TempDir Path dir;

  // ---- fixtures (mirroring AccountingBootstrapCatchupTest) ------------------------------------

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static IngestBlock block(long slot, int hashByte, long blockNo, byte[] issuer) {
    return new IngestBlock(
        new IndexPoint(slot, filled(32, hashByte)), blockNo, List.of(), 6, 0, issuer);
  }

  /** The settled epoch-0 block at {@code T_imm}. */
  private static IngestBlock settledBlock() {
    return block(10, 0xA1, 0, POOL_A);
  }

  /** The gap block at {@code T_idx} (crosses the epoch-1 boundary), fetched over the relay. */
  private static IngestBlock gapBlock() {
    return block(120, 0xB1, 1, POOL_A);
  }

  private static LedgerAccountingProjection genesisSeeded() {
    return AccountingProviderTestFixture.accounting(EPOCH);
  }

  /** A projection folded up to {@code T_imm} (the settled-store fold's landing point). */
  private static LedgerAccountingProjection foldedToTimm() {
    LedgerAccountingProjection accounting = genesisSeeded();
    accounting.apply(settledBlock());
    return accounting;
  }

  /**
   * A scripted source that intersects at {@code expectedFrom} and emits the given events in order.
   */
  private static ChainSyncFollower.BlockSource scripted(
      IndexPoint expectedFrom, ChainEvent... events) {
    return (resumeFrom, sink) -> {
      assertEquals(Optional.of(expectedFrom), resumeFrom, "relay fetch intersects at T_imm");
      for (ChainEvent e : events) {
        sink.accept(e);
      }
    };
  }

  // ---- positive: fetch the gap, catch up, checkpoint -----------------------------------------

  @Test
  void fetchesTheGapFromTheRelayAndCheckpointsAtTheIndexTip() throws Exception {
    LedgerAccountingProjection accounting = foldedToTimm();
    IndexPoint tImm = settledBlock().point();
    IndexPoint tIdx = gapBlock().point();
    Path checkpointDir = dir.resolve("projections");

    assertEquals(
        tImm, accounting.tip().orElseThrow(), "pre-condition: settled fold landed at T_imm");
    assertEquals(0L, accounting.currentEpoch(), "still epoch 0 (the boundary block is the gap)");

    AccountingRelayCatchup.Result result =
        AccountingRelayCatchup.run(
            accounting,
            tIdx,
            scripted(tImm, new ChainEvent.RollForward(gapBlock())),
            checkpointDir);

    assertEquals(1L, result.folded(), "the one gap block was fetched and folded");
    assertEquals(AccountingRelayCatchup.Outcome.REACHED_TIP, result.outcome(), "reached T_idx");
    assertTrue(result.reachedTip(), "the gap is fully closed");
    assertEquals(tIdx, accounting.tip().orElseThrow(), "accounting caught up to the index tip");
    assertEquals(1L, accounting.currentEpoch(), "the fetched boundary block ticked to epoch 1");

    // A checkpoint at T_idx so the next restart restores instantly (paid once).
    assertTrue(result.checkpoint().isPresent(), "a checkpoint is written at the index tip");
    assertEquals(tIdx, result.checkpoint().orElseThrow().tip(), "checkpoint tip == index tip");
    Optional<AccountingCheckpointStore.Loaded> loaded =
        AccountingCheckpointStore.read(checkpointDir);
    assertTrue(loaded.isPresent(), "the checkpoint reads back from disk");
    assertEquals(tIdx, loaded.orElseThrow().tip(), "persisted checkpoint tip == T_idx");
    LedgerAccountingProjection restored =
        AccountingProviderTestFixture.restored(
            loaded.orElseThrow().providerCheckpoint().orElseThrow(), EPOCH);
    assertEquals(1L, restored.currentEpoch(), "the checkpoint captured the caught-up epoch");
    assertEquals(tIdx, restored.tip().orElseThrow(), "the checkpoint captured the exact tip");
  }

  // ---- positive: a multi-block gap, delivered in order ---------------------------------------

  @Test
  void foldsAMultiBlockGapInOrderStoppingExactlyAtTheIndexTip() throws Exception {
    LedgerAccountingProjection accounting = foldedToTimm();
    IndexPoint tImm = settledBlock().point();
    // Two more settled-epoch-1 blocks BEFORE the boundary block would just be more epoch-0 blocks;
    // instead use two post-T_imm blocks then the boundary block as the index tip.
    IngestBlock g1 = block(20, 0xA2, 1, POOL_A);
    IngestBlock g2 = block(30, 0xA3, 2, POOL_A);
    IngestBlock g3 = block(120, 0xB1, 3, POOL_A); // the boundary crossing = T_idx
    IndexPoint tIdx = g3.point();
    // A trailing block PAST the index tip the relay would keep streaming — must NOT be folded.
    IngestBlock past = block(130, 0xC1, 4, POOL_A);

    AccountingRelayCatchup.Result result =
        AccountingRelayCatchup.run(
            accounting,
            tIdx,
            scripted(
                tImm,
                new ChainEvent.RollForward(g1),
                new ChainEvent.RollForward(g2),
                new ChainEvent.RollForward(g3),
                new ChainEvent.RollForward(past)),
            dir.resolve("projections"));

    assertEquals(3L, result.folded(), "exactly the three gap blocks up to T_idx were folded");
    assertEquals(AccountingRelayCatchup.Outcome.REACHED_TIP, result.outcome(), "stopped at T_idx");
    assertEquals(tIdx, accounting.tip().orElseThrow(), "did not run past the index tip");
    assertTrue(result.checkpoint().isPresent(), "checkpoint written at the index tip");
  }

  // ---- rollback during the short fetch is handled --------------------------------------------

  @Test
  void handlesARollbackDuringTheFetch() throws Exception {
    LedgerAccountingProjection accounting = foldedToTimm();
    IndexPoint tImm = settledBlock().point();
    IngestBlock forkG1 = block(20, 0xF1, 1, POOL_A); // a fork block the relay first offers
    IngestBlock g1 = block(20, 0xA2, 1, POOL_A); // the canonical block after a rollback
    IngestBlock g2 = block(120, 0xB1, 2, POOL_A); // boundary crossing = T_idx
    IndexPoint tIdx = g2.point();

    AccountingRelayCatchup.Result result =
        AccountingRelayCatchup.run(
            accounting,
            tIdx,
            scripted(
                tImm,
                new ChainEvent.RollForward(forkG1),
                new ChainEvent.RollBackward(tImm), // reorg back to T_imm
                new ChainEvent.RollForward(g1),
                new ChainEvent.RollForward(g2)),
            dir.resolve("projections"));

    assertEquals(
        AccountingRelayCatchup.Outcome.REACHED_TIP, result.outcome(), "recovered to T_idx");
    assertEquals(tIdx, accounting.tip().orElseThrow(), "landed on the canonical index tip");
    assertTrue(result.checkpoint().isPresent(), "checkpoint written after the reorg resolved");
  }

  // ---- negative: intersect-not-found ⇒ clean fallback, no checkpoint --------------------------

  @Test
  void intersectNotFoundFallsBackWithNoCheckpoint() throws Exception {
    LedgerAccountingProjection accounting = foldedToTimm();
    IndexPoint tImm = settledBlock().point();
    IndexPoint tIdx = gapBlock().point();
    Path checkpointDir = dir.resolve("projections");

    // The peer did not have T_imm and (like N2nBlockSource's origin fallback) streams from before
    // it: the first delivery is a block BEFORE the resume floor.
    IngestBlock beforeFloor = block(5, 0x99, 0, POOL_A);
    AccountingRelayCatchup.Result result =
        AccountingRelayCatchup.run(
            accounting,
            tIdx,
            scripted(tImm, new ChainEvent.RollForward(beforeFloor)),
            checkpointDir);

    assertEquals(0L, result.folded(), "no gap block folded on an intersect-not-found");
    assertEquals(
        AccountingRelayCatchup.Outcome.INTERSECT_NOT_FOUND,
        result.outcome(),
        "detected the fallback");
    assertFalse(result.reachedTip(), "did not reach the index tip");
    assertTrue(result.checkpoint().isEmpty(), "NO checkpoint on the fallback");
    assertEquals(tImm, accounting.tip().orElseThrow(), "accounting stays as-of T_imm (unchanged)");
    assertTrue(AccountingCheckpointStore.read(checkpointDir).isEmpty(), "no checkpoint file");
  }

  // ---- negative: a peer error mid-fetch ⇒ clean fallback, no checkpoint -----------------------

  @Test
  void peerErrorFallsBackWithNoCheckpoint() throws Exception {
    LedgerAccountingProjection accounting = foldedToTimm();
    IndexPoint tImm = settledBlock().point();
    IndexPoint tIdx = gapBlock().point();
    Path checkpointDir = dir.resolve("projections");

    ChainSyncFollower.BlockSource erroring =
        (resumeFrom, sink) -> {
          throw new IOException("peer reset");
        };
    AccountingRelayCatchup.Result result =
        AccountingRelayCatchup.run(accounting, tIdx, erroring, checkpointDir);

    assertEquals(
        AccountingRelayCatchup.Outcome.PEER_ERROR, result.outcome(), "peer error surfaced");
    assertTrue(result.checkpoint().isEmpty(), "NO checkpoint on a peer error");
    assertEquals(tImm, accounting.tip().orElseThrow(), "accounting stays as-of T_imm");
    assertTrue(AccountingCheckpointStore.read(checkpointDir).isEmpty(), "no checkpoint file");
  }

  // ---- negative: already caught up (T_imm == T_idx) ⇒ no fetch --------------------------------

  @Test
  void alreadyAtTheIndexTipDoesNotFetch() throws Exception {
    LedgerAccountingProjection accounting = foldedToTimm();
    IndexPoint tImm = settledBlock().point();
    boolean[] streamed = {false};
    ChainSyncFollower.BlockSource guard = (resumeFrom, sink) -> streamed[0] = true;

    // indexTip == the accounting tip: no gap ⇒ a no-op that never touches the source.
    AccountingRelayCatchup.Result result =
        AccountingRelayCatchup.run(accounting, tImm, guard, dir.resolve("projections"));

    assertEquals(0L, result.folded(), "nothing to fetch");
    assertFalse(streamed[0], "the source is never streamed when already caught up");
    assertTrue(result.checkpoint().isEmpty(), "no checkpoint (no gap to close)");
    assertEquals(tImm, accounting.tip().orElseThrow(), "projection unchanged");
  }

  // ---- BUG-2: a lagging relay cannot wedge startup (idle timeout) -----------------------------

  @Test
  @Timeout(30)
  void aRelayStuckAtItsTipTimesOutAndLandsShortWithNoCheckpoint() throws Exception {
    LedgerAccountingProjection accounting = foldedToTimm();
    IndexPoint tImm = settledBlock().point();
    IndexPoint tIdx = gapBlock().point();
    Path checkpointDir = dir.resolve("projections");

    // A relay whose tip is at/behind T_idx: it delivers NOTHING and blocks (as N2nBlockSource does
    // in AwaitReply at the peer's tip). The watchdog must abandon the fetch rather than block here.
    ChainSyncFollower.BlockSource stuck =
        (resumeFrom, sink) -> new CountDownLatch(1).await(); // blocks until interrupted

    AccountingRelayCatchup.Result result =
        AccountingRelayCatchup.run(accounting, tIdx, stuck, checkpointDir, Duration.ofMillis(150));

    assertEquals(
        AccountingRelayCatchup.Outcome.TIMED_OUT,
        result.outcome(),
        "idle at the relay tip → abort");
    assertFalse(result.reachedTip(), "did not reach the index tip");
    assertTrue(result.checkpoint().isEmpty(), "NO checkpoint on a timeout");
    assertEquals(tImm, accounting.tip().orElseThrow(), "accounting stays as-of T_imm (unchanged)");
    assertTrue(AccountingCheckpointStore.read(checkpointDir).isEmpty(), "no checkpoint file");
  }

  @Test
  @Timeout(30)
  void aProgressingFetchUnderAGenerousTimeoutStillReachesTheTipAndCheckpoints() throws Exception {
    LedgerAccountingProjection accounting = foldedToTimm();
    IndexPoint tIdx = gapBlock().point();
    Path checkpointDir = dir.resolve("projections");

    // The watchdog is idle-based, so a source that actually delivers the gap block reaches the tip
    // well within a generous timeout — the bound never false-aborts a progressing fetch.
    ChainSyncFollower.BlockSource delivering =
        (resumeFrom, sink) -> sink.accept(new ChainEvent.RollForward(gapBlock()));

    AccountingRelayCatchup.Result result =
        AccountingRelayCatchup.run(
            accounting, tIdx, delivering, checkpointDir, Duration.ofSeconds(20));

    assertEquals(
        AccountingRelayCatchup.Outcome.REACHED_TIP,
        result.outcome(),
        "reached T_idx under timeout");
    assertEquals(1L, result.folded(), "the gap block was folded on the worker thread");
    assertEquals(tIdx, accounting.tip().orElseThrow(), "caught up to the index tip");
    assertTrue(result.checkpoint().isPresent(), "a checkpoint is written at the index tip");
  }

  // ---- #34: retry/resume across a mid-fetch connection drop ----------------------------------

  /**
   * A scripted source that drops (throws) mid-gap after folding {@code first}, then on the RETRIED
   * {@code stream()} call re-delivers {@code first} (the intersection block) and delivers {@code
   * second} to complete. Proves reconnect+resume from the last-folded tip <b>and</b> that the
   * re-delivered intersection block is skipped, not double-applied (the projection throws on a
   * non-monotonic apply).
   */
  private static final class DropThenResumeSource implements ChainSyncFollower.BlockSource {
    private final IndexPoint firstFrom;
    private final IngestBlock first;
    private final IndexPoint resumeFrom;
    private final IngestBlock second;
    final AtomicInteger calls = new AtomicInteger();

    DropThenResumeSource(
        IndexPoint firstFrom, IngestBlock first, IndexPoint resumeFrom, IngestBlock second) {
      this.firstFrom = firstFrom;
      this.first = first;
      this.resumeFrom = resumeFrom;
      this.second = second;
    }

    @Override
    public void stream(Optional<IndexPoint> resume, java.util.function.Consumer<ChainEvent> sink)
        throws Exception {
      int call = calls.incrementAndGet();
      if (call == 1) {
        assertEquals(Optional.of(firstFrom), resume, "first fetch intersects at T_imm");
        sink.accept(new ChainEvent.RollForward(first));
        throw new java.io.IOException("mux channel closed"); // the relay drops the connection
      }
      assertEquals(
          Optional.of(resumeFrom), resume, "the reconnect resumes from the last-folded tip");
      sink.accept(new ChainEvent.RollForward(first)); // re-delivered intersection block — must skip
      sink.accept(new ChainEvent.RollForward(second));
    }
  }

  @Test
  void reconnectsAndResumesAfterAMidGapConnectionDropThenCheckpoints() throws Exception {
    LedgerAccountingProjection accounting = foldedToTimm();
    IndexPoint tImm = settledBlock().point();
    IngestBlock g1 = block(20, 0xA2, 1, POOL_A); // a mid-gap block folded before the drop
    IngestBlock g2 = block(120, 0xB1, 2, POOL_A); // the boundary crossing = T_idx
    IndexPoint tIdx = g2.point();
    Path checkpointDir = dir.resolve("projections");

    DropThenResumeSource source = new DropThenResumeSource(tImm, g1, g1.point(), g2);
    AccountingRelayCatchup.RetryPolicy retry =
        new AccountingRelayCatchup.RetryPolicy(
            3, java.time.Duration.ZERO, java.time.Duration.ZERO, java.time.Duration.ZERO);

    AccountingRelayCatchup.Result result =
        AccountingRelayCatchup.run(accounting, tIdx, source, checkpointDir, retry);

    assertEquals(2, source.calls.get(), "one drop + one successful reconnect = two stream() calls");
    assertEquals(
        AccountingRelayCatchup.Outcome.REACHED_TIP,
        result.outcome(),
        "the resumed fetch reached T_idx (was degraded before the retry fix)");
    assertEquals(
        2L, result.folded(), "g1 (pre-drop) + g2 (post-reconnect) — no double-apply of g1");
    assertEquals(
        tIdx, accounting.tip().orElseThrow(), "caught up to the index tip across the drop");
    assertEquals(1L, accounting.currentEpoch(), "the boundary block ticked to epoch 1");
    assertEquals(tIdx, accounting.tip().orElseThrow(), "the resumed fold reaches the exact tip");
    assertTrue(result.checkpoint().isPresent(), "a checkpoint is written at the reached index tip");
    assertEquals(tIdx, result.checkpoint().orElseThrow().tip(), "checkpoint tip == index tip");
  }

  @Test
  void exhaustingTheRetryBudgetLandsShortWithNoCheckpoint() throws Exception {
    LedgerAccountingProjection accounting = foldedToTimm();
    IndexPoint tImm = settledBlock().point();
    IndexPoint tIdx = gapBlock().point();
    Path checkpointDir = dir.resolve("projections");

    // A relay that drops on EVERY connection, never delivering a gap block. The retry loop must
    // give
    // up cleanly after the bounded attempts — not spin forever, not checkpoint.
    AtomicInteger calls = new AtomicInteger();
    ChainSyncFollower.BlockSource alwaysDrops =
        (resume, sink) -> {
          calls.incrementAndGet();
          throw new java.io.IOException("mux channel closed");
        };
    AccountingRelayCatchup.RetryPolicy retry =
        new AccountingRelayCatchup.RetryPolicy(
            3, java.time.Duration.ZERO, java.time.Duration.ZERO, java.time.Duration.ZERO);

    AccountingRelayCatchup.Result result =
        AccountingRelayCatchup.run(accounting, tIdx, alwaysDrops, checkpointDir, retry);

    assertEquals(3, calls.get(), "exactly maxAttempts stream() calls, then it gives up");
    assertEquals(
        AccountingRelayCatchup.Outcome.PEER_ERROR, result.outcome(), "the last drop is surfaced");
    assertFalse(result.reachedTip(), "did not reach the index tip");
    assertEquals(0L, result.folded(), "no gap block ever folded");
    assertTrue(result.checkpoint().isEmpty(), "NO checkpoint after exhausting the retries");
    assertEquals(tImm, accounting.tip().orElseThrow(), "accounting stays as-of T_imm (unchanged)");
    assertTrue(AccountingCheckpointStore.read(checkpointDir).isEmpty(), "no checkpoint file");
  }

  // ---- #42: an aborted / timed-out fetch force-closes the block source ------------------------

  /** A source that blocks until {@link #close()} is called, recording that the close happened. */
  private static final class StuckCloseTrackingSource implements ChainSyncFollower.BlockSource {
    final AtomicBoolean closeCalled = new AtomicBoolean(false);
    private final CountDownLatch released = new CountDownLatch(1);

    @Override
    public void stream(Optional<IndexPoint> resume, java.util.function.Consumer<ChainEvent> sink)
        throws Exception {
      released.await(); // blocks like N2nBlockSource in AwaitReply at the peer's tip
    }

    @Override
    public void close() {
      closeCalled.set(true);
      released
          .countDown(); // in production Mux.close() makes the blocking read throw; here: unblock
    }
  }

  @Test
  @Timeout(30)
  void aTimedOutFetchForceClosesTheBlockSourceSoTheWorkerUnwinds() throws Exception {
    LedgerAccountingProjection accounting = foldedToTimm();
    IndexPoint tImm = settledBlock().point();
    IndexPoint tIdx = gapBlock().point();
    Path checkpointDir = dir.resolve("projections");

    StuckCloseTrackingSource stuck = new StuckCloseTrackingSource();
    AccountingRelayCatchup.Result result =
        AccountingRelayCatchup.run(
            accounting, tIdx, stuck, checkpointDir, java.time.Duration.ofMillis(150));

    assertEquals(
        AccountingRelayCatchup.Outcome.TIMED_OUT,
        result.outcome(),
        "idle at the relay tip → abort");
    assertTrue(
        stuck.closeCalled.get(),
        "the source's close() was invoked so the blocking worker unwinds promptly (#42)");
    assertTrue(result.checkpoint().isEmpty(), "NO checkpoint on a timeout");
    assertEquals(tImm, accounting.tip().orElseThrow(), "accounting stays as-of T_imm (unchanged)");
  }
}
