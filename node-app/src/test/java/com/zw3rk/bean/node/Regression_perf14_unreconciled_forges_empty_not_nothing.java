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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * <b>Losing a won leader slot because the MEMPOOL is behind is a worse trade than forging an empty
 * block.</b>
 *
 * <p>Measured on the magic-164 producer under a 200 tx/s flood (2026-08-28, with readiness timing
 * deployed): reconciliation after each applied block costs O(mempool), so the window during which
 * the forge is blind grows with the backlog — 2,189 ms at 9,793 transactions, 9,022 ms at 29,949.
 * The windows run back to back, so at that depth the producer cannot forge for more than half the
 * time, on a network that hands out a slot every second. Two won leader slots were lost this way.
 *
 * <p>The #204 gate is right that a body drawn from a mempool which predates the selected tip forges
 * an INVALID block. But that is an argument against the BODY, not against the block. An empty body
 * is valid against any tip. So when the mempool is behind, forge an empty block rather than forfeit
 * the slot: the pool keeps its block and its chain contribution, and only the fees are lost — and a
 * skipped slot loses those too.
 *
 * <p><b>The exception is a reorg.</b> Inside a reorg bracket the CHAIN is mid-change, not merely the
 * mempool, and a block forged then may extend a branch that is about to lose. There we still skip.
 * The distinction is exactly the reorg bracket, which the prune sink already tracks.
 */
final class Regression_perf14_unreconciled_forges_empty_not_nothing {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static StoredBlock block(long blockNo, long slot, int hashByte) {
    return new StoredBlock(blockNo, slot, filled(32, hashByte), new byte[0], new byte[0]);
  }

  private static LedgerPoint pointOf(StoredBlock b) {
    return new LedgerPoint(b.slotNo(), b.hash());
  }

  private static Mempool armed() {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(new Transaction.Input(filled(32, 0x01), 0), UtxoEntry.ofCoin(10_000_000L));
    return new Mempool(base, new ProtocolParams(0, 0), 0, 1 << 20);
  }

  @Test
  @DisplayName("(-) mempool behind, chain settled: forge an EMPTY block, do not forfeit the slot")
  void anUnreconciledMempoolOutsideAReorgStillForgesAnEmptyBlock() {
    Mempool mempool = armed();
    StoredBlock parent = block(100, 1_000, 0xAA);
    StoredBlock applied = block(101, 1_001, 0xBB);

    mempool.publishRevalidatedAt(pointOf(parent));
    ForgeLoop.ForgeableGate gate =
        ProducerWiring.composeMempoolReadiness(null, mempool, true);
    assertTrue(gate.decide(1_050, Optional.of(parent)).forge(), "reconciled tip forges normally");
    assertFalse(
        gate.decide(1_050, Optional.of(parent)).emptyBody(),
        "and it draws a real body — the mempool describes this very tip");

    // The block was applied to the chain and the mempool has not caught up yet. This is the
    // ROUTINE case that dominated the flood, not a reorg: the chain is settled, only the mempool
    // lags.
    mempool.publishRevalidatedAt(null);
    ForgeLoop.Verdict verdict = gate.decide(1_051, Optional.of(applied));

    assertTrue(
        verdict.forge(),
        "the slot must NOT be forfeited: the chain is settled and an empty body is valid against"
            + " any tip. Skipping here is how two won leader slots were lost at 30k mempool depth.");
    assertTrue(
        verdict.emptyBody(),
        "but the body MUST be empty — drawing from a mempool that predates the tip is exactly the"
            + " invalid block #204 exists to prevent");
  }

  @Test
  @DisplayName("(+) inside a reorg the chain itself is mid-change — still skip, never forge")
  void anUnreconciledMempoolInsideAReorgStillSkips() {
    Mempool mempool = armed();
    StoredBlock tip = block(101, 1_001, 0xBB);
    mempool.publishRevalidatedAt(null);

    mempool.publishReorgInFlight(true);
    ForgeLoop.Verdict verdict =
        ProducerWiring.composeMempoolReadiness(null, mempool, true).decide(1_051, Optional.of(tip));

    assertFalse(
        verdict.forge(),
        "a reorg bracket is open: the branch this would extend may be the one about to lose, so"
            + " forging even an empty block is wrong");
  }

  @Test
  @DisplayName("(+) an inner gate's SKIP still wins — readiness never overrides a born-orphan veto")
  void anInnerSkipIsNotOverridden() {
    Mempool mempool = armed();
    StoredBlock tip = block(101, 1_001, 0xBB);
    mempool.publishRevalidatedAt(null);

    ForgeLoop.ForgeableGate inner = (slot, t) -> ForgeLoop.Verdict.skip();
    assertFalse(
        ProducerWiring.composeMempoolReadiness(inner, mempool, true)
            .decide(1_051, Optional.of(tip))
            .forge(),
        "the born-orphan veto outranks readiness — an empty block on a doomed tip helps nobody");
  }
}
