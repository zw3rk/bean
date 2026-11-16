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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression test for {@code MEM9-1}: {@link Mempool#measures} resolved reference scripts against
 * the live post-spend working set, so every held transaction's own spent inputs resolved to {@code
 * null} and {@code reference_scripts_bytes} undercounted (0 for a fully-spent snapshot). The
 * measure now replays the snapshot over a progressive view rooted at the pre-mempool base.
 */
final class Regression_mem9_1_measures_pre_spend_reference_scripts {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction.Output out(long coin) {
    return new Transaction.Output(MempoolTxs.spenderAddress(), Transaction.Value.ada(coin));
  }

  /** A tx spending {@code inputs} into one {@code coin} output; its id is its body's hash. */
  private static Mempool.Tx tx(List<Transaction.Input> inputs, long coin) {
    Transaction t = new Transaction(id(0), inputs, List.of(out(coin)), 0);
    return MempoolTxs.ofSpender(t);
  }

  private static byte[] id(int n) {
    return com.zw3rk.bean.crypto.Blake2b.hash256(new byte[] {(byte) n});
  }

  private static long refScriptsBytes(Mempool mempool, List<Mempool.Tx> txs) {
    return mempool.measures(txs, 0).stream()
        .filter(m -> m.name().equals("reference_scripts_bytes"))
        .mapToLong(Mempool.MeasureAggregate::size)
        .sum();
  }

  @Test
  void measuresCountsReferenceScriptsOfAlreadySpentInputs() {
    // (-) pre-fix this is 0: admission already spent input a out of the working set the old
    // measure resolved through. (+) the pre-mempool base still carries a's 100-byte script.
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    tip.put(a, new UtxoEntry(1000, null, MultiAsset.EMPTY, 100));
    Mempool mempool = new Mempool(tip, null, -1, 1 << 20);

    Mempool.Tx tx1 = tx(List.of(a), 1000);
    assertTrue(mempool.add(tx1), "tx spending the ref-script-carrying input admits");

    assertEquals(100, refScriptsBytes(mempool, List.of(tx1)));
  }

  @Test
  void measuresChainedDependentSeesProducerOutput() {
    // (-) pre-fix this is 0 as well. (+) tx1's 100-byte input script counts once; tx2 spends
    // tx1's plain output, which the progressive view picks up from the earlier delta replay.
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    tip.put(a, new UtxoEntry(1000, null, MultiAsset.EMPTY, 100));
    Mempool mempool = new Mempool(tip, null, -1, 1 << 20);

    Mempool.Tx tx1 = tx(List.of(a), 1000);
    assertTrue(mempool.add(tx1), "producer admits");
    Transaction.Input produced = new Transaction.Input(tx1.transaction().txId(), 0);
    Mempool.Tx tx2 = tx(List.of(produced), 1000);
    assertTrue(mempool.add(tx2), "chained dependent admits");

    assertEquals(100, refScriptsBytes(mempool, List.of(tx1, tx2)));
  }

  @Test
  void measuresZeroWhenNoReferenceScripts() {
    // (+) passes before and after the fix: inputs without scripts contribute nothing.
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    tip.put(a, UtxoEntry.ofCoin(1000));
    Mempool mempool = new Mempool(tip, null, -1, 1 << 20);

    Mempool.Tx tx1 = tx(List.of(a), 1000);
    assertTrue(mempool.add(tx1), "plain tx admits");

    assertEquals(0, refScriptsBytes(mempool, List.of(tx1)));
  }
}
