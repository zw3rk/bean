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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * PERF-8 (deep review 2026-07-13): on each adopted block the follow thread re-validates the mempool
 * against the now-current live UTxO. The former no-arg {@code revalidate()} cleared the whole
 * mempool and re-ran full Conway phase-1 (Ed25519 witness verification, value conservation, the
 * whole check suite) on <em>every</em> held tx — a per-block CPU/alloc spike under the one monitor
 * that also gates every TxSubmission2 provider, inbound consumer and N2C admission, and it runs 32×
 * serially during a catch-up batch.
 *
 * <p>The incremental fast path re-checks only what an adopted block can change for an
 * already-admitted tx — input availability and the validity interval — and keeps every other rule's
 * (base-/slot-independent) verdict. This pins the correctness contract: the incremental path drops
 * <b>exactly</b> the transactions a full rebuild would, so the accept/reject outcome and arrival
 * order are byte-identical. The oracle is a second mempool driven through the full-rebuild path
 * ({@code revalidate(Map)}) over the same block-updated base (the project's synthetic-ground-truth
 * discipline — no external node needed).
 */
final class Regression_perf8_incremental_revalidate {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** The fixture's name for tx {@code n}: its id before HC29 made the id the body hash. */
  private static byte[] label(int n) {
    return Blake2b.hash256(new byte[] {(byte) n});
  }

  /** HC29: label hex -> the real id (body hash) of the tx last built under that label. */
  private static final Map<String, byte[]> REAL = new java.util.concurrent.ConcurrentHashMap<>();

  /** The real id of tx {@code n} once built, else its label (an input no tx produced). */
  private static byte[] id(int n) {
    byte[] label = label(n);
    return REAL.getOrDefault(HexFormat.of().formatHex(label), label);
  }

  private static Mempool.Tx labelled(byte[] label, Mempool.Tx held) {
    REAL.put(HexFormat.of().formatHex(label), held.transaction().txId());
    return held;
  }

  /** An output to the fixture spender: a later tx spends it with the spender's witness (F4). */
  private static Transaction.Output out(long coin) {
    return new Transaction.Output(MempoolTxs.spenderAddress(), Transaction.Value.ada(coin));
  }

  private static Mempool.Tx tx(byte[] txId, List<Transaction.Input> inputs, long coin) {
    Transaction t = new Transaction(txId, inputs, List.of(out(coin)), 0);
    return labelled(txId, MempoolTxs.ofSpender(t));
  }

  /** A tx with an explicit {@code invalid_hereafter} (validity-interval end). */
  private static Mempool.Tx txExpiringAt(byte[] txId, Transaction.Input input, long invalidAfter) {
    Transaction t =
        new Transaction(
            txId,
            List.of(input),
            List.of(out(1000)),
            0,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.of(invalidAfter)),
            MultiAsset.EMPTY);
    return labelled(txId, MempoolTxs.ofSpender(t));
  }

  private static Transaction.Input in(int seed) {
    return new Transaction.Input(filled(32, seed), 0);
  }

  private static Map<Transaction.Input, UtxoEntry> base(Transaction.Input... ins) {
    Map<Transaction.Input, UtxoEntry> m = new HashMap<>();
    for (Transaction.Input i : ins) {
      m.put(i, UtxoEntry.ofCoin(1000));
    }
    return m;
  }

  private static List<String> idHexes(List<Mempool.Tx> held) {
    List<String> out = new ArrayList<>(held.size());
    for (Mempool.Tx t : held) {
      out.add(HEX.formatHex(t.transaction().txId()));
    }
    return out;
  }

  @Test
  void dropsTheConflictingTxAndItsDependentButKeepsUnrelatedTxs() {
    Transaction.Input a = in(0x0A);
    Transaction.Input b = in(0x0B);
    Map<Transaction.Input, UtxoEntry> live = base(a, b);
    Mempool mempool = new Mempool(live, null, -1, 1 << 20);

    Mempool.Tx t1 = tx(label(1), List.of(a), 1000); // spends A (an on-chain input)
    Mempool.Tx t2 = tx(label(2), List.of(b), 1000); // spends B — unrelated to the block
    Mempool.Tx t3 = tx(label(3), List.of(new Transaction.Input(id(1), 0)), 1000); // chained on t1
    assertTrue(mempool.add(t1));
    assertTrue(mempool.add(t2));
    assertTrue(mempool.add(t3));
    assertEquals(3, mempool.size());

    // An adopted block spends A on-chain (the UTxO sink removed it from the live base).
    live.remove(a);
    mempool.revalidate(); // incremental fast path

    assertEquals(
        List.of(HEX.formatHex(id(2))),
        idHexes(mempool.snapshot()),
        "only the tx whose input the block spent (t1) and its dependent (t3) drop; t2 is kept");
    assertFalse(mempool.hasTx(id(1)), "t1 dropped: its input A was spent on-chain");
    assertFalse(mempool.hasTx(id(3)), "t3 dropped: it chained on the dropped t1 (cascade)");
    assertTrue(mempool.hasTx(id(2)), "t2 kept: its input B is untouched");
  }

  @Test
  void keepsEveryTxWhenTheBlockTouchesNoHeldInput() {
    Transaction.Input a = in(0x0A);
    Transaction.Input b = in(0x0B);
    Transaction.Input unrelated = in(0x0D);
    Map<Transaction.Input, UtxoEntry> live = base(a, b, unrelated);
    Mempool mempool = new Mempool(live, null, -1, 1 << 20);
    assertTrue(mempool.add(tx(label(1), List.of(a), 1000)));
    assertTrue(mempool.add(tx(label(2), List.of(b), 1000)));

    // A block that spent only inputs no held tx references.
    live.remove(unrelated);
    mempool.revalidate();

    assertEquals(
        List.of(HEX.formatHex(id(1)), HEX.formatHex(id(2))),
        idHexes(mempool.snapshot()),
        "no held input was touched → nothing drops, arrival order preserved");
  }

  @Test
  void dropsATxWhoseValidityIntervalExpiredAsTheSlotAdvanced() {
    Transaction.Input a = in(0x0A);
    Map<Transaction.Input, UtxoEntry> live = base(a);
    Mempool mempool = new Mempool(live, null, -1, 1 << 20);
    mempool.setCurrentSlot(100);
    assertTrue(
        mempool.add(txExpiringAt(label(1), a, 200)),
        "admitted at slot 100 (invalid_hereafter 200)");

    // The block advanced the tip past invalid_hereafter; its input is still present.
    mempool.setCurrentSlot(250);
    mempool.revalidate();

    assertEquals(
        0, mempool.size(), "the now-expired tx (250 >= 200) drops on incremental revalidate");
  }

  @Test
  void incrementalMatchesFullRebuildOutcomeExactly() {
    // Synthetic ground truth: run the SAME block-updated base through both the incremental path and
    // the full-rebuild path and assert byte-identical survivor sets + order. A dependency chain
    // (t3->t1, t4->t3) plus an independent tx (t2) and a second chain (t6->t5) exercise the
    // cascade.
    Transaction.Input a = in(0x0A);
    Transaction.Input b = in(0x0B);
    Transaction.Input e = in(0x0E);

    Map<Transaction.Input, UtxoEntry> baseInc = base(a, b, e);
    Map<Transaction.Input, UtxoEntry> baseFull = base(a, b, e);
    Mempool incremental = new Mempool(baseInc, null, -1, 1 << 20);
    Mempool full = new Mempool(baseFull, null, -1, 1 << 20);

    List<Mempool.Tx> txs =
        List.of(
            tx(label(1), List.of(a), 1000), // spends A
            tx(label(2), List.of(b), 1000), // spends B (independent)
            tx(label(3), List.of(new Transaction.Input(id(1), 0)), 1000), // chains on t1
            tx(label(4), List.of(new Transaction.Input(id(3), 0)), 1000), // chains on t3
            tx(label(5), List.of(e), 1000), // spends E
            tx(label(6), List.of(new Transaction.Input(id(5), 0)), 1000)); // chains on t5
    for (Mempool.Tx t : txs) {
      assertTrue(incremental.add(t), "admit into incremental mempool");
      assertTrue(full.add(t), "admit into oracle mempool");
    }
    assertEquals(6, incremental.size());
    assertEquals(6, full.size());

    // The adopted block spends A on-chain in BOTH bases (identically).
    baseInc.remove(a);
    baseFull.remove(a);

    incremental
        .revalidate(); // no-arg: incremental fast path (base object unchanged, pparams stable)
    full.revalidate(new HashMap<>(baseFull)); // Map overload: the full-rebuild oracle

    assertEquals(
        idHexes(full.snapshot()),
        idHexes(incremental.snapshot()),
        "incremental drops exactly the txs a full rebuild does, in the same arrival order");
    // Ground truth: t1 (input A gone), t3 (->t1), t4 (->t3) cascade out; t2, t5, t6 survive.
    assertEquals(
        List.of(HEX.formatHex(id(2)), HEX.formatHex(id(5)), HEX.formatHex(id(6))),
        idHexes(incremental.snapshot()),
        "the A-rooted chain cascades out; the independent tx and the E-rooted chain survive");
  }
}
