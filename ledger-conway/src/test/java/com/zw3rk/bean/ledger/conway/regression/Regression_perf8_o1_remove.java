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
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * PERF-8 (deep review 2026-07-13): the mempool holds its transactions in an id-keyed {@link
 * java.util.LinkedHashMap}, so dropping a confirmed transaction when its block is adopted is an
 * O(1) keyed removal — not the O(n) {@code List.remove(Object)} scan+shift the former {@code
 * List<Tx>} store paid per confirmed txid on the follow thread (which runs under the one mempool
 * monitor that also gates every TxSubmission2 provider, inbound consumer and N2C admission).
 *
 * <p>This pins the observable contract the optimisation must preserve: removal is <b>by key</b>
 * (only the confirmed tx goes) and the surviving transactions keep their <b>arrival order</b> (the
 * order block inclusion and TxSubmission2 announcement rely on) — even when the removed tx sits in
 * the middle of the held set.
 */
final class Regression_perf8_o1_remove {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] id(int n) {
    return Blake2b.hash256(new byte[] {(byte) n});
  }

  /** A no-credential (bootstrap-header 0x80) output — spendable later without a vkey witness. */
  private static Transaction.Output out(long coin) {
    return new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.noCredential(), Transaction.Value.ada(coin));
  }

  private static Mempool.Tx tx(byte[] txId, Transaction.Input input, long coin) {
    Transaction t = new Transaction(txId, List.of(input), List.of(out(coin)), 0);
    return MempoolTxs.of(t);
  }

  private static String hex(Mempool.Tx tx) {
    return HEX.formatHex(tx.transaction().txId());
  }

  /** The tx-id hexes of a held-set snapshot, in the order it returned them (arrival order). */
  private static List<String> idHexes(List<Mempool.Tx> held) {
    List<String> out = new ArrayList<>(held.size());
    for (Mempool.Tx t : held) {
      out.add(HEX.formatHex(t.transaction().txId()));
    }
    return out;
  }

  @Test
  void keyedRemovalDropsOnlyTheConfirmedTxAndPreservesArrivalOrder() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Transaction.Input b = new Transaction.Input(filled(32, 0x0B), 0);
    Transaction.Input c = new Transaction.Input(filled(32, 0x0C), 0);
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    tip.put(a, UtxoEntry.ofCoin(1000));
    tip.put(b, UtxoEntry.ofCoin(1000));
    tip.put(c, UtxoEntry.ofCoin(1000));
    Mempool mempool = new Mempool(tip, null, -1, 1 << 20);

    // HC29: each tx's id is the hash of its body and its size its CBOR length.
    Mempool.Tx t1 = tx(id(1), a, 1000);
    Mempool.Tx t2 = tx(id(2), b, 1000);
    Mempool.Tx t3 = tx(id(3), c, 1000);
    assertTrue(mempool.add(t1));
    assertTrue(mempool.add(t2));
    assertTrue(mempool.add(t3));
    assertEquals(
        List.of(hex(t1), hex(t2), hex(t3)), idHexes(mempool.snapshot()), "held in arrival order");
    assertEquals(
        Mempool.measure(t1) + Mempool.measure(t2) + Mempool.measure(t3), mempool.byteSize());

    // A block confirms the MIDDLE tx: drop it by id (O(1) keyed removal).
    mempool.remove(List.of(t2.transaction().txId()));

    assertEquals(2, mempool.size());
    assertFalse(mempool.hasTx(t2.transaction().txId()), "the confirmed tx is gone");
    assertTrue(mempool.hasTx(t1.transaction().txId()), "an unrelated tx is untouched");
    assertTrue(mempool.hasTx(t3.transaction().txId()), "an unrelated tx is untouched");
    assertEquals(
        List.of(hex(t1), hex(t3)),
        idHexes(mempool.snapshot()),
        "the survivors keep their arrival order across a middle removal");
    assertEquals(
        Mempool.measure(t1) + Mempool.measure(t3),
        mempool.byteSize(),
        "only the removed tx's bytes are reclaimed");
  }

  @Test
  void removingManyConfirmedTxsLeavesTheRemainderInArrivalOrder() {
    // A 32-block-style drain: build a larger held set, confirm a scattered subset in one remove(),
    // and assert the remainder is exactly the complement, still in arrival order.
    int n = 40;
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    Transaction.Input[] inputs = new Transaction.Input[n];
    for (int i = 0; i < n; i++) {
      inputs[i] = new Transaction.Input(id(i), 0);
      tip.put(inputs[i], UtxoEntry.ofCoin(1000));
    }
    Mempool mempool = new Mempool(tip, null, -1, 1 << 20);
    Mempool.Tx[] txs = new Mempool.Tx[n];
    for (int i = 0; i < n; i++) {
      txs[i] = tx(id(100 + i), inputs[i], 1000);
      assertTrue(mempool.add(txs[i]), "admit tx " + i);
    }
    assertEquals(n, mempool.size());

    // Confirm every 3rd tx.
    List<byte[]> confirmed = new ArrayList<>();
    List<String> expectedSurvivors = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      if (i % 3 == 0) {
        confirmed.add(txs[i].transaction().txId());
      } else {
        expectedSurvivors.add(hex(txs[i]));
      }
    }
    mempool.remove(confirmed);

    assertEquals(expectedSurvivors.size(), mempool.size());
    assertEquals(
        expectedSurvivors,
        idHexes(mempool.snapshot()),
        "the un-confirmed txs remain, in their original arrival order");
  }
}
