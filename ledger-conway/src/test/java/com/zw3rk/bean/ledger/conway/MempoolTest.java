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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The mempool's orchestration: validate against the tip-plus-mempool state, chain dependent
 * transactions, reject double-spends and missing inputs, honour the byte budget, and re-validate on
 * a tip change. Uses script-locked outputs (address header 0x10), which need no vkey witness, to
 * focus on the mempool logic rather than witness construction.
 */
final class MempoolTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A script-locked output (header 0x10) — spendable later without a vkey witness. */
  private static Transaction.Output out(long coin) {
    return new Transaction.Output(filled(29, 0x10), Transaction.Value.ada(coin));
  }

  private static Mempool.Tx tx(byte[] id, List<Transaction.Input> inputs, long coin, int size) {
    Transaction t = new Transaction(id, inputs, List.of(out(coin)), 0);
    return new Mempool.Tx(t, new WitnessSet(List.of()), size);
  }

  private static byte[] id(int n) {
    return Blake2b.hash256(new byte[] {(byte) n});
  }

  private Map<Transaction.Input, UtxoEntry> tipWith(Transaction.Input input, long coin) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(input, UtxoEntry.ofCoin(coin));
    return utxo;
  }

  @Test
  void acceptsValidTransactionsAndChainsDependents() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Mempool mempool = new Mempool(tipWith(a, 1000), null, -1, 1 << 20);

    Mempool.Tx t1 = tx(id(1), List.of(a), 1000, 100);
    assertTrue(mempool.add(t1), "a valid tx spending a tip UTxO is accepted");

    // t2 spends t1's output (Input(id1, 0)) — a chained, mempool-dependent tx.
    Mempool.Tx t2 = tx(id(2), List.of(new Transaction.Input(id(1), 0)), 1000, 100);
    assertTrue(mempool.add(t2), "a tx spending a mempool output chains correctly");

    assertEquals(2, mempool.size());
    assertEquals(200, mempool.byteSize());
    assertEquals(2, mempool.snapshot().size());
  }

  @Test
  void rejectsDoubleSpendsAndMissingInputs() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Mempool mempool = new Mempool(tipWith(a, 1000), null, -1, 1 << 20);

    assertTrue(mempool.add(tx(id(1), List.of(a), 1000, 100)));
    assertFalse(
        mempool.add(tx(id(2), List.of(a), 1000, 100)),
        "spending an already-spent input is rejected");
    assertFalse(
        mempool.add(tx(id(3), List.of(new Transaction.Input(filled(32, 0xFF), 0)), 1000, 100)),
        "spending an unknown input is rejected");
    assertEquals(1, mempool.size(), "rejections leave the mempool unchanged");
  }

  @Test
  void enforcesTheByteBudget() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Mempool mempool = new Mempool(tipWith(a, 1000), null, -1, 150);

    assertTrue(mempool.add(tx(id(1), List.of(a), 1000, 100)));
    assertFalse(
        mempool.add(tx(id(2), List.of(new Transaction.Input(id(1), 0)), 1000, 100)),
        "a tx that would exceed the byte budget is rejected");
    assertEquals(1, mempool.size());
  }

  @Test
  void revalidateDropsTransactionsTheNewTipInvalidates() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Mempool mempool = new Mempool(tipWith(a, 1000), null, -1, 1 << 20);
    assertTrue(mempool.add(tx(id(1), List.of(a), 1000, 100)));

    // The adopted block spent A, so the new tip no longer has it: the tx must drop.
    mempool.revalidate(new HashMap<>());
    assertEquals(0, mempool.size(), "a tx whose input is gone is dropped on revalidation");
    assertEquals(0, mempool.byteSize());
  }
}
