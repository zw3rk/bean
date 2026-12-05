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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Async-mode ({@code P1}) tests for {@link MempoolPruneBlockSink}: the single {@code
 * bean-mempool-prune} worker reconciles the mempool FIFO off the block-adoption critical path.
 *
 * <p>Every ordering test runs the same script against a synchronous sink (the oracle: identical
 * reconcile code, inline) and an async sink, and asserts the async run converges to the sync state
 * after each barrier — so any reordering, lost op, or coalescing-across-a-batch would fail.
 */
final class MempoolPruneBlockSinkAsyncTest {

  private static final long BARRIER_SECONDS = 30;

  private static byte[] fixture(String path) throws IOException {
    try (InputStream in = MempoolPruneBlockSinkAsyncTest.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IOException("missing fixture: " + path);
      }
      return in.readAllBytes();
    }
  }

  /**
   * Rebuild a standalone Conway tx ({@code [body, wits, is_valid, aux/null]}) from a block tx.
   */
  private static byte[] standalone(ConwayBlockBody.BlockTransaction bt) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(bt.bodyBytes())
            .writeEncoded(bt.witnessBytes())
            .writeBool(bt.valid());
    if (bt.auxBytes() != null) {
      w.writeEncoded(bt.auxBytes());
    } else {
      w.writeNull();
    }
    return w.toByteArray();
  }

  /** A mempool seeded with every transaction of the fixture block. */
  private static Mempool seededMempool(byte[] rawBlock) {
    Mempool mempool = Mempool.witnessesValid(10_000_000);
    BlockView view = BlockView.decode(rawBlock);
    ConwayBlockBody body = ConwayBlockBody.decode(view.bodySegments());
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      mempool.admit(standalone(bt));
    }
    return mempool;
  }

  private static Long readinessSlot(Mempool mempool) {
    LedgerPoint at = mempool.revalidatedAt();
    return at == null ? null : at.slot();
  }

  private static void assertState(
      String step, Mempool syncMem, Mempool asyncMem, int expectedSize, Long expectedSlot) {
    assertEquals(expectedSize, syncMem.snapshot().size(), step + ": sync size");
    assertEquals(expectedSize, asyncMem.snapshot().size(), step + ": async size");
    assertEquals(expectedSlot, readinessSlot(syncMem), step + ": sync readiness");
    assertEquals(expectedSlot, readinessSlot(asyncMem), step + ": async readiness");
  }

  private static void assertSameState(String step, Mempool syncMem, Mempool asyncMem, Long slot) {
    assertEquals(
        syncMem.snapshot().size(), asyncMem.snapshot().size(), step + ": async matches sync size");
    assertEquals(slot, readinessSlot(syncMem), step + ": sync readiness");
    assertEquals(slot, readinessSlot(asyncMem), step + ": async readiness");
  }

  private static boolean reconciled(MempoolPruneBlockSink sink) throws InterruptedException {
    return sink.awaitReconciled(BARRIER_SECONDS, TimeUnit.SECONDS);
  }

  // (+) The adoption path never blocks on the prune: applyBlock returns at once even while the
  // worker is parked inside pruneConfirmed.

  @Test
  void applyBlockReturnsImmediatelyWhilePruneIsBlocked() throws Exception {
    byte[] rawBlock = fixture("/block/preview-conway-block-txs.cbor");
    BlockView view = BlockView.decode(rawBlock);
    LedgerPoint tip = new LedgerPoint(view.header().slot(), view.headerHash());

    // Warm the decode path once so class loading / JIT never lands inside the timed region.
    Mempool warmup = seededMempool(rawBlock);
    new MempoolPruneBlockSink(warmup).applyBlock(tip, rawBlock);

    Mempool mempool = seededMempool(rawBlock);
    int seeded = mempool.snapshot().size();
    assertTrue(seeded > 0, "fixture block carries txs to prune");
    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    sink.setAsync(true);
    try {
      long elapsedNanos;
      // The test thread holds the mempool monitor, so the worker cannot enter pruneConfirmed's
      // synchronized section; the adoption thread needs no mempool lock (decode only + enqueue).
      // The monitor is re-entrant, so the size read below still observes the unpruned set.
      synchronized (mempool) {
        long start = System.nanoTime();
        sink.applyBlock(tip, rawBlock);
        elapsedNanos = System.nanoTime() - start;
        assertTrue(
            elapsedNanos < TimeUnit.MILLISECONDS.toNanos(25),
            "applyBlock must return immediately while the prune is blocked, took "
                + TimeUnit.NANOSECONDS.toMillis(elapsedNanos)
                + " ms");
        assertEquals(
            seeded, mempool.snapshot().size(), "blocked prune must not have drained yet");
      }
      assertTrue(reconciled(sink), "worker drains once the monitor is released");
      assertEquals(0, mempool.snapshot().size(), "released prune drains the block's txs");
      assertEquals(tip.slot(), readinessSlot(mempool), "readiness re-arms at the adopted tip");
    } finally {
      sink.close();
    }
  }

  // (+) FIFO: applyBlock + rollbackTo + begin/endReorgBatch (+ the adoption scope) reconcile in
  // submission order. Lockstep against the synchronous sink: after every barrier the async state
  // must equal the sync state after the same prefix.

  @Test
  void fifoOrderingMatchesSyncAcrossApplyRollbackAndBatch() throws Exception {
    byte[] rawBlock = fixture("/block/preview-conway-block-txs.cbor");
    BlockView view = BlockView.decode(rawBlock);
    long baseSlot = view.header().slot();
    byte[] baseHash = view.headerHash();
    LedgerPoint p1 = new LedgerPoint(baseSlot, baseHash);
    LedgerPoint p2 = new LedgerPoint(baseSlot + 1, baseHash);
    LedgerPoint p3 = new LedgerPoint(baseSlot + 2, baseHash);
    LedgerPoint p0 = new LedgerPoint(0, new byte[32]);

    Mempool syncMem = seededMempool(rawBlock);
    Mempool asyncMem = seededMempool(rawBlock);
    int seeded = syncMem.snapshot().size();
    assertTrue(seeded > 0, "fixture block carries txs to prune");
    assertEquals(seeded, asyncMem.snapshot().size(), "both oracles start from the same held set");

    MempoolPruneBlockSink sync = new MempoolPruneBlockSink(syncMem);
    MempoolPruneBlockSink async = new MempoolPruneBlockSink(asyncMem);
    async.setAsync(true);
    BlockSink.AdoptionScope syncScope = sync.adoptionScope();
    BlockSink.AdoptionScope asyncScope = async.adoptionScope();
    try {
      // 1. Immediate apply: both prune inline / on the worker and re-arm at p1.
      sync.applyBlock(p1, rawBlock);
      async.applyBlock(p1, rawBlock);
      assertTrue(reconciled(async), "barrier after apply p1");
      assertState("apply p1", syncMem, asyncMem, 0, baseSlot);
      assertEquals(1, sync.pruneCallsForTest(), "sync pruned once");
      assertEquals(1, async.pruneCallsForTest(), "async pruned once");

      // 2. Open the batch: readiness withdraws, nothing prunes yet.
      sync.beginReorgBatch();
      async.beginReorgBatch();
      assertTrue(reconciled(async), "barrier settles Begin on the worker");
      assertState("begin batch", syncMem, asyncMem, 0, null);

      // 3. In-batch apply only accumulates; the held set is untouched.
      sync.applyBlock(p2, rawBlock);
      async.applyBlock(p2, rawBlock);
      // Settle the worker so the next rollback's caller-side forward verdict sees the same
      // worker-owned state (batching open, readiness withdrawn) the sync path sees inline.
      assertTrue(reconciled(async), "barrier settles the accumulated apply");
      assertState("batch apply p2", syncMem, asyncMem, 0, null);

      // 4. In-batch rollback clears the accumulation and re-admits above p1; readiness stays
      // withdrawn (recorded for the flush, not published).
      sync.rollbackTo(p1);
      async.rollbackTo(p1);
      assertTrue(reconciled(async), "barrier after in-batch rollback");
      assertSameState("in-batch rollback", syncMem, asyncMem, null);

      // 5. A second in-batch apply re-accumulates after the rollback cleared the chunk.
      sync.applyBlock(p3, rawBlock);
      async.applyBlock(p3, rawBlock);
      assertTrue(reconciled(async), "barrier after re-accumulating apply");
      assertSameState("batch apply p3", syncMem, asyncMem, null);

      // 6. The flush prunes the chunk union once and re-arms at the chunk tip.
      sync.endReorgBatch();
      async.endReorgBatch();
      assertTrue(reconciled(async), "barrier after flush");
      assertState("flush", syncMem, asyncMem, 0, baseSlot + 2);
      assertEquals(2, sync.pruneCallsForTest(), "sync pruned twice total (no hidden pass)");
      assertEquals(2, async.pruneCallsForTest(), "async pruned twice total (no hidden pass)");

      // 7. Unwind to genesis: every drained tx is re-admitted, readiness rewinds to p0.
      // The worker is settled (step 6 barrier), so the forward verdict is deterministic.
      sync.rollbackTo(p0);
      async.rollbackTo(p0);
      assertTrue(reconciled(async), "barrier after unwind");
      assertSameState("rollback p0", syncMem, asyncMem, 0L);

      // 8. Closing the scope only clears the in-flight flags; the reconciled state stands.
      syncScope.close();
      asyncScope.close();
      assertTrue(reconciled(async), "barrier after scope close");
      assertSameState("scope close", syncMem, asyncMem, 0L);
    } finally {
      async.close();
    }
  }

  // (+) Coalescing: consecutive queued immediate prunes collapse into a single pruneConfirmed —
  // the union of ids, the union of spends (poisoned to the full pass when ANY block was
  // unaccountable), published at the latest tip.

  @Test
  void consecutivePrunesCoalesceUnderBacklog() throws Exception {
    byte[] rawBlock = fixture("/block/preview-conway-block-txs.cbor");
    BlockView view = BlockView.decode(rawBlock);
    long baseSlot = view.header().slot();
    byte[] baseHash = view.headerHash();

    Mempool mempool = seededMempool(rawBlock);
    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    sink.setAsync(true);
    CountDownLatch gate = new CountDownLatch(1);
    sink.workerGateForTest(gate);
    try {
      for (int i = 0; i < 5; i++) {
        sink.applyBlock(new LedgerPoint(baseSlot + i, baseHash), rawBlock);
      }
      assertEquals(
          0, sink.pruneCallsForTest(), "worker parked on the gate: nothing reconciled yet");
      gate.countDown();
      assertTrue(reconciled(sink), "barrier after the backlog drains");
      assertEquals(
          1, sink.pruneCallsForTest(), "five backlogged prunes coalesce into a single call");
      assertEquals(0, mempool.snapshot().size(), "the coalesced prune still drains every block");
      assertEquals(
          baseSlot + 4, readinessSlot(mempool), "the coalesced prune publishes the latest tip");
      assertTrue(sink.workerAliveForTest(), "the worker is still parked for the next block");
    } finally {
      gate.countDown();
      sink.close();
    }
  }

  // (-) A block that fails to decode is quarantined through the queue (fail closed, readiness
  // withdrawn) and must not kill the worker: the next block still reconciles.

  @Test
  void decodeFailureDoesNotKillWorker() throws Exception {
    byte[] rawBlock = fixture("/block/preview-conway-block-txs.cbor");
    BlockView view = BlockView.decode(rawBlock);
    LedgerPoint tip = new LedgerPoint(view.header().slot(), view.headerHash());

    Mempool mempool = seededMempool(rawBlock);
    int seeded = mempool.snapshot().size();
    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    sink.setAsync(true);
    try {
      assertDoesNotThrow(
          () -> sink.applyBlock(new LedgerPoint(1, new byte[32]), new byte[] {0x00, 0x01, 0x02}),
          "an undecodable block is quarantined, never thrown");
      assertTrue(reconciled(sink), "the worker processes the failure and reaches the barrier");
      assertTrue(sink.workerAliveForTest(), "the worker survives the decode failure");
      assertNull(readinessSlot(mempool), "a failed block stays fail-closed: no readiness");
      assertEquals(seeded, mempool.snapshot().size(), "a failed block drains nothing");

      sink.applyBlock(tip, rawBlock);
      assertTrue(reconciled(sink), "barrier after the next good block");
      assertTrue(sink.workerAliveForTest(), "the worker is still reconciling after the failure");
      assertEquals(0, mempool.snapshot().size(), "the next block still reconciles");
      assertEquals(tip.slot(), readinessSlot(mempool), "readiness re-arms at the good tip");
    } finally {
      sink.close();
    }
  }

  // (-) An unexpected exception inside a worker-side reconcile step is contained (logged,
  // readiness withdrawn) and the worker keeps reconciling subsequent blocks. A null rollback
  // point cannot survive the rewind, so it deterministically faults the worker step via the
  // public API; nothing escapes to the caller.

  @Test
  void unexpectedReconcileFailureDoesNotKillWorker() throws Exception {
    byte[] rawBlock = fixture("/block/preview-conway-block-txs.cbor");
    BlockView view = BlockView.decode(rawBlock);
    LedgerPoint tip = new LedgerPoint(view.header().slot(), view.headerHash());

    Mempool mempool = seededMempool(rawBlock);
    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    sink.setAsync(true);
    try {
      assertDoesNotThrow(() -> sink.rollbackTo(null), "the fault surfaces on the worker, not here");
      assertTrue(reconciled(sink), "the barrier completes: the worker moved past the failure");
      assertTrue(sink.workerAliveForTest(), "the worker survives the failed reconcile step");

      sink.applyBlock(tip, rawBlock);
      assertTrue(reconciled(sink), "barrier after the next block");
      assertEquals(0, mempool.snapshot().size(), "subsequent blocks still reconcile");
      assertEquals(tip.slot(), readinessSlot(mempool), "readiness re-arms at the new tip");
    } finally {
      sink.close();
    }
  }

  // (-) close() drains every queued reconcile in FIFO before stopping the worker, is idempotent,
  // leaves no thread behind, and turns further submissions fail-fast.

  @Test
  void closeDrainsQueueStopsWorkerAndRejectsLateSubmissions() throws Exception {
    byte[] rawBlock = fixture("/block/preview-conway-block-txs.cbor");
    BlockView view = BlockView.decode(rawBlock);
    long baseSlot = view.header().slot();
    byte[] baseHash = view.headerHash();
    LedgerPoint p1 = new LedgerPoint(baseSlot, baseHash);
    LedgerPoint p2 = new LedgerPoint(baseSlot + 1, baseHash);

    Mempool mempool = seededMempool(rawBlock);
    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    sink.setAsync(true);
    assertTrue(sink.workerAliveForTest(), "async boot starts the worker");

    // No barrier: close itself must drain these two queued prunes before the worker exits.
    sink.applyBlock(p1, rawBlock);
    sink.applyBlock(p2, rawBlock);
    sink.close();

    assertFalse(sink.workerAliveForTest(), "close stops the worker thread: no leak");
    assertEquals(0, mempool.snapshot().size(), "close drains queued prunes before stopping");
    assertEquals(baseSlot + 1, readinessSlot(mempool), "the drain publishes the latest tip");

    assertDoesNotThrow(sink::close, "close is idempotent");
    assertThrows(
        IllegalStateException.class,
        () -> sink.applyBlock(new LedgerPoint(baseSlot + 2, baseHash), rawBlock),
        "late applyBlock fails fast instead of being silently dropped");
    assertThrows(
        IllegalStateException.class,
        () -> sink.rollbackTo(p1),
        "late rollbackTo fails fast instead of being silently dropped");
    assertThrows(
        IllegalStateException.class, sink::beginReorgBatch, "late beginReorgBatch fails fast");
    assertThrows(IllegalStateException.class, sink::endReorgBatch, "late endReorgBatch fails fast");

    // A barrier after close returns at once: everything submitted was already reconciled by the
    // drain above, so there is nothing left to wait for.
    assertDoesNotThrow(() -> sink.awaitReconciled(), "post-close barrier returns immediately");
    assertTrue(
        sink.awaitReconciled(1, TimeUnit.SECONDS), "post-close timed barrier reports reconciled");
  }

  // (regression) awaitReconciled() is the barrier: it returns only after every block submitted
  // before it has been reconciled. While the worker is parked the timed overload reports the
  // outstanding work instead of hanging; in sync mode it is a no-op.

  @Test
  void awaitReconciledBarrierGuaranteesPriorReconciliation() throws Exception {
    byte[] rawBlock = fixture("/block/preview-conway-block-txs.cbor");
    BlockView view = BlockView.decode(rawBlock);
    long baseSlot = view.header().slot();
    byte[] baseHash = view.headerHash();

    Mempool mempool = seededMempool(rawBlock);
    int seeded = mempool.snapshot().size();
    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    sink.setAsync(true);
    CountDownLatch gate = new CountDownLatch(1);
    sink.workerGateForTest(gate);
    try {
      sink.applyBlock(new LedgerPoint(baseSlot, baseHash), rawBlock);
      sink.applyBlock(new LedgerPoint(baseSlot + 1, baseHash), rawBlock);
      assertFalse(
          sink.awaitReconciled(100, TimeUnit.MILLISECONDS),
          "timed barrier reports outstanding work while the worker is parked");
      assertEquals(
          seeded, mempool.snapshot().size(), "nothing is reconciled before the barrier passes");
      gate.countDown();
      sink.awaitReconciled();
      assertEquals(0, mempool.snapshot().size(), "the barrier guarantees both blocks reconciled");
      assertEquals(
          baseSlot + 1, readinessSlot(mempool), "the barrier guarantees the latest tip published");
    } finally {
      gate.countDown();
      sink.close();
    }

    // Sync mode has no worker: the barrier is an immediate no-op, never a hang.
    MempoolPruneBlockSink sync = new MempoolPruneBlockSink(seededMempool(rawBlock));
    assertDoesNotThrow(() -> sync.awaitReconciled(), "sync barrier returns immediately");
    assertTrue(sync.awaitReconciled(1, TimeUnit.SECONDS), "sync timed barrier reports reconciled");
  }
}
