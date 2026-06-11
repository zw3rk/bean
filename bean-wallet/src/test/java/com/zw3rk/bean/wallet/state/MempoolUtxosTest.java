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
package com.zw3rk.bean.wallet.state;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Mempool-aware spendable-UTxO reconciliation.
 *
 * <p>Regression context: a second send while a first was in flight re-selected the UTxO the pending
 * tx had already spent, and the node rejected it ("input not found in UTxO: cf49b72f…#1"). The
 * spendable set must drop pending-spent inputs and offer pending change instead.
 */
final class MempoolUtxosTest {

  private static WalletState.UtxoEntry utxo(String txid, int ix, long lovelace) {
    return new WalletState.UtxoEntry(txid, ix, lovelace, "60" + txid);
  }

  private static MempoolView.Entry send(
      String txid, List<String> inputs, List<MempoolView.Out> outputs) {
    return new MempoolView.Entry(
        txid, 200, 0, -5_165_985, Set.of(0), true, inputs, 165_985, outputs);
  }

  private static MempoolView.Out out(String key, long lovelace, boolean ours) {
    return new MempoolView.Out(key, "60" + key, lovelace, ours);
  }

  @Test
  void dropsAPendingSpentInputAndOffersThePendingChange() {
    // Confirmed: a small 5-ADA UTxO and the big 9984-ADA change from a prior tx.
    var confirmed = List.of(utxo("aa", 0, 5_000_000), utxo("bb", 1, 9_984_000_000L));
    // A pending send spends bb#1 → 5 ADA to a stranger (cc#0) + 9979 ADA change back to us (cc#1).
    var pending =
        List.of(
            send(
                "cc",
                List.of("bb#1"),
                List.of(out("cc#0", 5_000_000, false), out("cc#1", 9_979_000_000L, true))));

    var spendable = MempoolUtxos.spendable(confirmed, pending);
    var keys = spendable.stream().map(u -> u.txIdHex() + "#" + u.index()).toList();

    assertFalse(keys.contains("bb#1"), "the UTxO the pending tx spends must NOT be offered again");
    assertTrue(keys.contains("aa#0"), "the untouched confirmed UTxO is still spendable");
    assertTrue(
        keys.contains("cc#1"), "the pending change is spendable (chain the next send off it)");
    assertFalse(keys.contains("cc#0"), "a foreign output is not ours to spend");
    assertEquals(
        5_000_000 + 9_979_000_000L,
        MempoolUtxos.balance(confirmed, pending),
        "spendable balance excludes the in-flight spend and counts the change");
  }

  @Test
  void chainedPendingOutputAlreadySpentIsNotOfferedTwice() {
    var confirmed = List.<WalletState.UtxoEntry>of();
    // tx1 produces our change c1#0; tx2 already spends c1#0 and produces c2#0 — only c2#0 is free.
    var pending =
        List.of(
            send("c1", List.of("seed#0"), List.of(out("c1#0", 8_000_000, true))),
            send("c2", List.of("c1#0"), List.of(out("c2#0", 7_800_000, true))));

    var keys =
        MempoolUtxos.spendable(confirmed, pending).stream()
            .map(u -> u.txIdHex() + "#" + u.index())
            .toList();
    assertFalse(keys.contains("c1#0"), "a pending output consumed by another pending tx is gone");
    assertTrue(keys.contains("c2#0"), "the tip of the pending chain is spendable");
  }

  @Test
  void withNoPendingTheConfirmedSetPassesThrough() {
    var confirmed = List.of(utxo("aa", 0, 5_000_000), utxo("bb", 1, 3_000_000));
    assertEquals(confirmed, MempoolUtxos.spendable(confirmed, List.of()));
    assertEquals(8_000_000, MempoolUtxos.balance(confirmed, List.of()));
  }
}
