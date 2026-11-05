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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.CompositeBlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Live 2026-10-31, magic-164: slot 1125921 was led and skipped with "the mempool was last
 * reconciled at null but the forge would build on 1125920:3ece5e81…", 99 ms before the follower
 * logged "adopted run … → tip block 49964 at slot 1125920" with no rollback. The producer runs
 * {@code -Dcardano.bean.forge.emptyOnUnreconciled=true}, whose empty-body escape exists for exactly
 * this case (the chain is settled, only the mempool lags), but every multi-peer adoption — a pure
 * forward extension included — goes through {@code ReorgCoordinator}, opens the adoption scope
 * (reorg-in-flight) and the reorg batch (readiness withdrawn), so the escape was never taken.
 *
 * <p>A forward-only adoption no longer counts as a reorg for the empty-body decision. The adoption
 * is forward-only when the coordinator's post-switch rollback lands on exactly the point the
 * mempool is reconciled with. A real rollback, an unreconciled mempool and the per-block failure
 * rollback all keep the skip. A NON-empty body still needs the mempool reconciled at the selected
 * tip (#204), and the default (flag off) is unchanged.
 */
final class Regression_empty_on_unreconciled_forward_adoption {

  // ── fixture ───────────────────────────────────────────────────────────────────────────────────

  private static byte[] hash(long slot, int variant) {
    byte[] h = new byte[32];
    h[28] = (byte) (slot >> 8);
    h[29] = (byte) slot;
    h[30] = (byte) variant;
    h[31] = (byte) 0xF0;
    return h;
  }

  private static byte[] raw(long slot) {
    return new byte[] {(byte) 0x82, (byte) slot, (byte) (slot >> 8)};
  }

  private static ChainDb.Block blk(long blockNo, long slot, int variant, byte[] prev) {
    return new ChainDb.Block(
        blockNo, slot, hash(slot, variant), prev, new byte[] {(byte) blockNo}, raw(slot));
  }

  private static LedgerPoint pointOf(ChainDb.Block b) {
    return new LedgerPoint(b.slotNo(), b.hash());
  }

  private static ReorgCoordinator.ForkBlock fork(ChainDb.Block b) {
    return new ReorgCoordinator.ForkBlock(b, pointOf(b), raw(b.slotNo()));
  }

  private static StoredBlock stored(ChainDb.Block b) {
    return new StoredBlock(b.blockNo(), b.slotNo(), b.hash(), new byte[0], new byte[0]);
  }

  private static final ChainDb.Block P = blk(0, 300, 0, new byte[0]);
  private static final LedgerPoint P_POINT = pointOf(P);

  private static ChainDb open(Path dir) {
    return new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100);
  }

  private static Mempool armed() {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(new Transaction.Input(new byte[32], 0), UtxoEntry.ofCoin(10_000_000L));
    return new Mempool(base, new ProtocolParams(0, 0), 0, 1 << 20);
  }

  private static ForgeLoop.ForgeableGate gate(Mempool mempool, boolean emptyOnUnreconciled) {
    return ProducerWiring.composeMempoolReadiness(null, mempool, emptyOnUnreconciled);
  }

  /**
   * A sink after the prune sink that consults the forge gate while the coordinator applies the
   * branch, i.e. inside the adoption bracket, on the tip the chain store has already switched to.
   */
  private static final class GateProbe implements BlockSink {
    final ChainDb db;
    final ForgeLoop.ForgeableGate gate;
    final AtomicReference<ForgeLoop.Verdict> seen = new AtomicReference<>();
    final AtomicReference<Optional<StoredBlock>> tipSeen = new AtomicReference<>();

    GateProbe(ChainDb db, ForgeLoop.ForgeableGate gate) {
      this.db = db;
      this.gate = gate;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      Optional<StoredBlock> tip = db.tip();
      tipSeen.set(tip);
      seen.set(gate.decide(point.slot() + 1, tip));
    }

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  // ── sink + gate ───────────────────────────────────────────────────────────────────────────────

  @Test
  @DisplayName("(-) forward-only adoption, mempool behind: the gate forges EMPTY, not skip")
  void aForwardOnlyAdoptionTakesTheEmptyBody() {
    Mempool mempool = armed();
    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    mempool.publishRevalidatedAt(P_POINT); // sinks and mempool at P
    StoredBlock t = stored(blk(1, 310, 0, P.hash()));

    try (BlockSink.AdoptionScope scope = sink.adoptionScope()) {
      sink.rollbackTo(P_POINT); // the coordinator's post-switch rollback: a no-op at P
      sink.beginReorgBatch();
      assertTrue(mempool.reorgInFlight(), "the bracket is open, as before");
      assertTrue(mempool.forwardAdoptionInFlight(), "and it is known to be forward-only");

      ForgeLoop.Verdict v = gate(mempool, true).decide(311, Optional.of(t));

      assertTrue(v.forge(), "the led slot is taken: the chain only moves forward");
      assertTrue(v.emptyBody(), "#204: never a body from a mempool that predates the tip");
      sink.endReorgBatch();
      assertFalse(mempool.forwardAdoptionInFlight(), "cleared with the batch");
    }
    assertFalse(mempool.forwardAdoptionInFlight());
    assertFalse(mempool.reorgInFlight());
  }

  @Test
  @DisplayName("(+) a real rollback inside the bracket still skips")
  void aRealRollbackStillSkips() {
    Mempool mempool = armed();
    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    ChainDb.Block a = blk(1, 310, 0, P.hash());
    mempool.publishRevalidatedAt(pointOf(a)); // sinks and mempool at A, above the ancestor P
    StoredBlock c = stored(blk(1, 305, 1, P.hash()));

    try (BlockSink.AdoptionScope scope = sink.adoptionScope()) {
      sink.rollbackTo(P_POINT); // rolls A back
      sink.beginReorgBatch();
      assertFalse(mempool.forwardAdoptionInFlight(), "a rollback is not forward-only");

      assertFalse(
          gate(mempool, true).decide(311, Optional.of(c)).forge(),
          "the branch may lose: skip, as before");
    }
  }

  @Test
  @DisplayName("(+) the per-block failure rollback inside the batch closes the escape again")
  void anInBatchRollbackClosesTheEscape() {
    Mempool mempool = armed();
    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    mempool.publishRevalidatedAt(P_POINT);
    StoredBlock t = stored(blk(1, 310, 0, P.hash()));

    try (BlockSink.AdoptionScope scope = sink.adoptionScope()) {
      sink.rollbackTo(P_POINT);
      sink.beginReorgBatch();
      assertTrue(mempool.forwardAdoptionInFlight());
      sink.rollbackTo(P_POINT); // a branch block failed to apply: chain + sinks roll back

      assertFalse(mempool.forwardAdoptionInFlight(), "the adoption is failing, not extending");
      assertFalse(gate(mempool, true).decide(311, Optional.of(t)).forge());
      sink.endReorgBatch();
    }
  }

  @Test
  @DisplayName("(+) before the post-switch rollback the adoption is not yet known to be forward")
  void theScopeIsPessimisticUntilTheRollback() {
    Mempool mempool = armed();
    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    mempool.publishRevalidatedAt(P_POINT);
    mempool.publishForwardAdoptionInFlight(true); // a stale value must not leak into a new scope
    StoredBlock t = stored(blk(1, 310, 0, P.hash()));

    try (BlockSink.AdoptionScope scope = sink.adoptionScope()) {
      assertFalse(mempool.forwardAdoptionInFlight(), "reset when the scope opens");
      assertFalse(gate(mempool, true).decide(311, Optional.of(t)).forge());
    }
  }

  @Test
  @DisplayName("(+) an unreconciled mempool at the rollback is not proof of a forward adoption")
  void anUnreconciledMempoolIsNotForward() {
    Mempool mempool = armed();
    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    mempool.publishRevalidatedAt(null); // a failed flush left it unknown
    StoredBlock t = stored(blk(1, 310, 0, P.hash()));

    try (BlockSink.AdoptionScope scope = sink.adoptionScope()) {
      sink.rollbackTo(P_POINT);
      sink.beginReorgBatch();
      assertFalse(mempool.forwardAdoptionInFlight(), "fail closed: unknown is not forward");
      assertFalse(gate(mempool, true).decide(311, Optional.of(t)).forge());
      sink.endReorgBatch();
    }
  }

  @Test
  @DisplayName("(+) a rollback outside an adoption scope never raises the flag")
  void aRollbackOutsideAScopeLeavesTheFlagDown() {
    Mempool mempool = armed();
    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    mempool.publishRevalidatedAt(P_POINT);
    sink.rollbackTo(P_POINT);
    assertFalse(mempool.forwardAdoptionInFlight());
  }

  @Test
  @DisplayName("(+) default OFF: a forward-only adoption still skips exactly as before")
  void defaultOffStillSkips() {
    Mempool mempool = armed();
    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    mempool.publishRevalidatedAt(P_POINT);
    StoredBlock t = stored(blk(1, 310, 0, P.hash()));

    try (BlockSink.AdoptionScope scope = sink.adoptionScope()) {
      sink.rollbackTo(P_POINT);
      sink.beginReorgBatch();
      assertTrue(mempool.forwardAdoptionInFlight());
      assertFalse(
          gate(mempool, false).decide(311, Optional.of(t)).forge(),
          "without -Dcardano.bean.forge.emptyOnUnreconciled the #204 skip is unchanged");
      sink.endReorgBatch();
    }
  }

  @Test
  @DisplayName("(+) after the flush the mempool is at the tip: a full body, never an empty one")
  void afterTheFlushTheBodyIsFull() {
    Mempool mempool = armed();
    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    mempool.publishRevalidatedAt(P_POINT);
    ChainDb.Block t = blk(1, 310, 0, P.hash());

    try (BlockSink.AdoptionScope scope = sink.adoptionScope()) {
      sink.rollbackTo(P_POINT);
      sink.beginReorgBatch();
      sink.endReorgBatch(); // no block applied: readiness back at P
      // Stand in for the flush of an applied T: the mempool now describes T.
      mempool.publishRevalidatedAt(pointOf(t));
      ForgeLoop.Verdict v = gate(mempool, true).decide(311, Optional.of(stored(t)));
      assertTrue(v.forge());
      assertFalse(v.emptyBody(), "reconciled at the selected tip: the normal body");
    }
  }

  // ── the real coordinator ──────────────────────────────────────────────────────────────────────

  private record Run(ForgeLoop.Verdict verdict, Optional<StoredBlock> tip) {}

  private static Run adopt(
      Path dir,
      boolean emptyOnUnreconciled,
      List<ChainDb.Block> before,
      LedgerPoint reconciledAt,
      ChainDb.Block ancestor,
      ChainDb.Block branchTip) {
    Mempool mempool = armed();
    try (ChainDb db = open(dir)) {
      for (ChainDb.Block b : before) {
        assertTrue(db.addBlock(b));
      }
      mempool.publishRevalidatedAt(reconciledAt);
      GateProbe probe = new GateProbe(db, gate(mempool, emptyOnUnreconciled));
      AdoptionSinkCoordinator adoption =
          new AdoptionSinkCoordinator(
              new CompositeBlockSink(List.of(new MempoolPruneBlockSink(mempool), probe)));
      ReorgCoordinator coordinator = new ReorgCoordinator(db, adoption);

      ReorgCoordinator.GuardedSwitch g =
          coordinator.reorgReportingGuarded(
              ancestor.hash(),
              pointOf(ancestor),
              List.of(fork(branchTip)),
              false,
              () -> true,
              List::of);

      assertTrue(g.result().switched(), "the fixture adoption switched");
      assertFalse(mempool.reorgInFlight(), "cleared at scope close");
      assertFalse(mempool.forwardAdoptionInFlight(), "cleared at scope close");
      assertNotNull(probe.seen.get(), "the gate was consulted inside the bracket");
      return new Run(probe.seen.get(), probe.tipSeen.get());
    }
  }

  @Test
  @DisplayName("(-) live shape: a forward adopted run, gate consulted mid-bracket → EMPTY forge")
  void coordinatorForwardRunForgesEmpty(@TempDir Path dir) {
    ChainDb.Block t = blk(1, 310, 0, P.hash());
    Run run = adopt(dir, true, List.of(P), P_POINT, P, t);

    assertEquals(310, run.tip().orElseThrow().slotNo(), "the store already holds the new tip");
    assertTrue(run.verdict().forge(), "a forward extension is not a reorg: the slot is taken");
    assertTrue(run.verdict().emptyBody(), "with an empty body (#204)");
    assertEquals(310, run.verdict().tip().orElseThrow().slotNo(), "on the adopted tip");
  }

  @Test
  @DisplayName("(+) a coordinator switch that rolls a block back still skips")
  void coordinatorRollbackSkips(@TempDir Path dir) {
    ChainDb.Block a = blk(1, 310, 0, P.hash());
    ChainDb.Block c = blk(1, 305, 1, P.hash());
    Run run = adopt(dir, true, List.of(P, a), pointOf(a), P, c);

    assertEquals(305, run.tip().orElseThrow().slotNo(), "the store switched to the other branch");
    assertFalse(run.verdict().forge(), "a real reorg: skip, as before");
  }

  @Test
  @DisplayName("(+) default OFF: the same forward run skips exactly as before")
  void coordinatorForwardRunDefaultOffSkips(@TempDir Path dir) {
    ChainDb.Block t = blk(1, 310, 0, P.hash());
    Run run = adopt(dir, false, List.of(P), P_POINT, P, t);

    assertFalse(run.verdict().forge(), "the #204 skip is the default");
  }
}
