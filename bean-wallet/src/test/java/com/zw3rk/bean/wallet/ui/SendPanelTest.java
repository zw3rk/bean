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
package com.zw3rk.bean.wallet.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.wallet.core.BuiltTransaction;
import com.zw3rk.bean.wallet.core.CoinSelector;
import com.zw3rk.bean.wallet.state.MempoolUtxos;
import com.zw3rk.bean.wallet.state.MempoolView;
import com.zw3rk.bean.wallet.state.WalletState;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The optimistic mempool entry for a just-accepted send.
 *
 * <p>Regression: after submitting a tx, the wallet did not reflect it until the next LocalTxMonitor
 * poll, so a follow-up send in that window re-spent the in-flight input and the node rejected it.
 * {@link SendPanel#pendingEntry} builds the entry that — inserted immediately — removes those
 * inputs from coin selection and offers the change to chain off.
 */
final class SendPanelTest {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] filled(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }

  @Test
  void pendingEntryRemovesItsInputsAndOffersChangeForTheNextSend() {
    byte[] inputTxId = filled(0xAA); // the 9984-ADA change we are now spending
    CoinSelector.Utxo selected = new CoinSelector.Utxo(inputTxId, 1, 9_984_000_000L, 60, null);
    BuiltTransaction built =
        new BuiltTransaction(
            new byte[300], // body bytes (size only matters here)
            List.of(),
            List.of(selected),
            165_985L, // fee
            9_984_000_000L, // total input
            9_979_000_000L, // change
            0L);
    byte[] txId = filled(0xCC);
    byte[] recipient = {0x60, 0x11};
    byte[] changeAddr = {0x60, 0x22};

    MempoolView.Entry entry =
        SendPanel.pendingEntry(txId, built, recipient, changeAddr, 0, 5_000_000L);

    String inputKey = HEX.formatHex(inputTxId) + "#1";
    String changeKey = HEX.formatHex(txId) + "#1";
    assertTrue(entry.inputs().contains(inputKey), "the spent input is recorded");
    assertEquals(2, entry.outputs().size(), "recipient + change");
    assertFalse(entry.outputs().get(0).ours(), "recipient output (index 0) is foreign");
    assertTrue(entry.outputs().get(1).ours(), "change output (index 1) is ours");
    assertEquals(changeKey, entry.outputs().get(1).key(), "change is at txid#1");
    assertEquals(-(5_000_000L + 165_985L), entry.netLovelace(), "net = -(sent + fee)");

    // Round trip: feeding this entry to coin selection drops the in-flight input and adds the
    // change
    // — exactly what lets a second send succeed before the next poll.
    var confirmed =
        List.of(new WalletState.UtxoEntry(HEX.formatHex(inputTxId), 1, 9_984_000_000L, "60aa"));
    var keys =
        MempoolUtxos.spendable(confirmed, List.of(entry)).stream()
            .map(u -> u.txIdHex() + "#" + u.index())
            .toList();
    assertFalse(keys.contains(inputKey), "the in-flight input is no longer spendable");
    assertTrue(keys.contains(changeKey), "the change is spendable for the next send");
  }
}
