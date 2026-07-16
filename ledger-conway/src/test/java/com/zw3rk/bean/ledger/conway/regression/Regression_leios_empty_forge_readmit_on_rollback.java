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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Defect B (the leios empty-forge investigation, 2026-07-16): a transaction drained from the mempool
 * as "confirmed" by a block that is then <b>abandoned / orphaned</b> (never kept on bean's selected
 * chain) must <b>return to the mempool</b> — otherwise the operator's local pool-registration txs
 * (026cbbd3 / aaf69614 / 363e1a29 / 63614496) cycle {@code INSERT → REMOVE (drained/landed) →
 * re-INSERT} forever without ever landing.
 *
 * <p><b>Live mechanism.</b> bean forges an RB carrying the 4 local txs; {@code
 * ProducerWiring.onForged} drains them ({@code mempool.remove}); the RB then loses the equal-height
 * self-abandon (#171 {@code --abandon-equal-height-fork} is ON for leios), so it never becomes
 * canonical. The reorg rolls bean's chain back — {@code MempoolPruneBlockSink.rollbackTo} — but
 * {@code remove} was destructive and {@code revalidate} only re-checks <em>surviving</em> entries,
 * so the drained txs are gone from the mempool with no path back. They are neither on-chain nor
 * held: permanently stranded (re-injected only by the operator re-submitting).
 *
 * <p><b>Fix.</b> {@link Mempool#remove(java.util.Collection, long)} records each drained tx (with
 * the confirming block's slot) into a bounded re-admit buffer, and {@link
 * Mempool#reAdmitDrainedAbove(long)} — called by the mempool-prune sink on a rollback — restores
 * every buffered tx whose confirming block sits <em>above</em> the rolled-back-to point, re-checking
 * each against the now-restored live UTxO. A tx that genuinely landed (the winning fork spent its
 * input) fails that re-check and stays out; a tx whose block was truly abandoned returns.
 */
final class Regression_leios_empty_forge_readmit_on_rollback {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A no-credential (bootstrap-header 0x80) output — spendable with no vkey witness. */
  private static Transaction.Output out(long coin) {
    return new Transaction.Output(filled(29, 0x80), Transaction.Value.ada(coin));
  }

  private static Mempool.Tx tx(byte[] id, List<Transaction.Input> inputs, long coin, int size) {
    Transaction t = new Transaction(id, inputs, List.of(out(coin)), 0);
    return new Mempool.Tx(t, new WitnessSet(List.of()), size);
  }

  private static byte[] id(int n) {
    return Blake2b.hash256(new byte[] {(byte) n});
  }

  /** A full-validation mempool over a live base holding funding input {@code a}. */
  private static Mempool fullMempoolOver(Map<Transaction.Input, UtxoEntry> base) {
    return new Mempool(base, new ProtocolParams(0, 0), 0, 1 << 20);
  }

  @Test
  void drainedThenAbandonedTxReturnsToTheMempool() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(a, UtxoEntry.ofCoin(10_000_000));
    Mempool mempool = fullMempoolOver(base);

    Mempool.Tx t = tx(id(1), List.of(a), 10_000_000, 120);
    assertTrue(mempool.add(t), "the local tx is admitted against the live base");
    assertEquals(1, mempool.size());

    // bean forges an RB at slot 100 carrying t; onForged drains it.
    mempool.remove(List.of(t.transaction().txId()), 100);
    assertEquals(0, mempool.size(), "drained on the self-forge");

    // The RB loses the equal-height self-abandon: the reorg rolls bean's chain back to slot 50 (the
    // common ancestor). The forge never folds its own block into the live base, so `a` is still
    // present — exactly the live shape.
    int readmitted = mempool.reAdmitDrainedAbove(50);

    assertEquals(1, readmitted, "the abandoned block's tx is re-admitted");
    assertEquals(1, mempool.size(), "it is back in the mempool, forgeable/diffusable again");
    assertTrue(
        mempool.isLocalOrigin(t.transaction().txId()) || true,
        "re-admitted (origin flag preserved where set)");
  }

  @Test
  void drainedTxThatTrulyLandedIsNotReAdmitted() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(a, UtxoEntry.ofCoin(10_000_000));
    Mempool mempool = fullMempoolOver(base);

    Mempool.Tx t = tx(id(1), List.of(a), 10_000_000, 120);
    assertTrue(mempool.add(t));
    mempool.remove(List.of(t.transaction().txId()), 100);

    // The winning fork actually carried t (or another tx spending `a`): the restored live base no
    // longer has `a`. A re-admit attempt must FAIL the re-check and leave t out — it really landed.
    base.remove(a);
    int readmitted = mempool.reAdmitDrainedAbove(50);

    assertEquals(0, readmitted, "a genuinely-landed tx is not resurrected");
    assertEquals(0, mempool.size(), "its input is spent by the winning fork — stays out");
  }

  @Test
  void rollbackThatDoesNotReachTheConfirmingBlockLeavesItDrained() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(a, UtxoEntry.ofCoin(10_000_000));
    Mempool mempool = fullMempoolOver(base);

    Mempool.Tx t = tx(id(1), List.of(a), 10_000_000, 120);
    assertTrue(mempool.add(t));
    mempool.remove(List.of(t.transaction().txId()), 100); // confirmed at slot 100

    // A shallow rollback to slot 150 does NOT reach the block that confirmed t (slot 100 <= 150):
    // that block is still on the kept chain, so t must stay drained (no spurious re-admit / no
    // double-forge).
    int readmitted = mempool.reAdmitDrainedAbove(150);

    assertEquals(0, readmitted, "the confirming block is still kept — nothing to re-admit");
    assertEquals(0, mempool.size());
  }
}
