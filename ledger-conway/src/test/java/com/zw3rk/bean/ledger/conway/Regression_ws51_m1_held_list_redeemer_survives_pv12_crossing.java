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

import static com.zw3rk.bean.ledger.conway.Phase2AdmitFixture.input;
import static com.zw3rk.bean.ledger.conway.Phase2AdmitFixture.scriptLocked;
import static com.zw3rk.bean.ledger.conway.Phase2AdmitFixture.v3;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * WS51 M1: upstream re-decodes every held mempool transaction at the Conway→Dijkstra hard fork
 * (cardano-ledger {@code a8202cd7f3}, {@code Dijkstra/Translation.hs:53-67}, {@code
 * translateEraThroughCBOR "TxWits"}), which hits {@code Alonzo/TxWits.hs:559-562}'s {@code fail
 * "List encoding of redeemers not supported starting with PV 12"} for a transaction still carrying
 * the legacy list-form redeemer container. bean's mempool full rebuild ({@link
 * Mempool#revalidate()} / {@code readd}) used to re-validate only the already-decoded {@link
 * Mempool.Tx} — never re-decoding the raw witness bytes at the new major — so such a transaction
 * stayed held (and forgeable) across the fork. A future mainnet Dijkstra HF, or a Musashi respin,
 * would then have the forge pack a block the network refuses.
 */
final class Regression_ws51_m1_held_list_redeemer_survives_pv12_crossing {

  @Test
  @DisplayName("(-) a held list-form-redeemer tx is dropped when the major crosses to 12")
  void heldListRedeemerTxIsDroppedAtTheHardFork() {
    WitnessSet.PlutusScript pass = v3(Phase2AdmitFixture.PASS);
    Transaction.Input spend = input(0x51, 0);
    Transaction.Input collateral = input(0xC5, 1);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spend, scriptLocked(pass, 3_000_000L));
    utxo.put(collateral, UtxoEntry.ofCoin(5_000_000L));
    Mempool mempool = Phase2AdmitFixture.mempool(utxo);
    mempool.setProtocolMajor(11); // Conway: the legacy list form is still legal

    byte[] tx = listRedeemerPlutusTx(spend, collateral, 3_000_000L, pass, 1_000_000L, 1_000_000L);
    Mempool.Result admitted = mempool.admit(tx);
    assertInstanceOf(Mempool.Accepted.class, admitted, describe(admitted));
    byte[] id = Phase2AdmitFixture.txId(tx);
    assertTrue(mempool.hasTx(id), "precondition: the list-redeemer tx is held under PV 11");

    mempool.setProtocolMajor(12); // the followed chain's tip crosses into Dijkstra

    assertFalse(
        mempool.hasTx(id),
        "PV12 must drop a held list-form-redeemer tx: upstream's mempool re-decode at the hard"
            + " fork refuses it (Dijkstra/Translation.hs:53-67 -> Alonzo/TxWits.hs:559-562)");
  }

  private static String describe(Mempool.Result result) {
    return result instanceof Mempool.Rejected r ? r.reason() : result.toString();
  }

  /** As {@link Phase2AdmitFixture#plutusTx}, but the redeemers use the LEGACY LIST container. */
  private static byte[] listRedeemerPlutusTx(
      Transaction.Input in,
      Transaction.Input collateral,
      long coin,
      WitnessSet.PlutusScript script,
      long mem,
      long steps) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeEncoded(inputsCbor(in))
            .writeUInt(1)
            .writeEncoded(outputsCbor(coin))
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(13)
            .writeEncoded(inputsCbor(collateral))
            .toByteArray();
    byte[] redeemers =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeUInt(0) // tag: spend
            .writeUInt(0) // index
            .writeUInt(0) // redeemer data: I 0
            .writeArrayHeader(2)
            .writeUInt(mem)
            .writeUInt(steps)
            .toByteArray();
    byte[] wits =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(5)
            .writeEncoded(redeemers)
            .writeUInt(7)
            .writeArrayHeader(1)
            .writeBytes(script.cbor())
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] inputsCbor(Transaction.Input... inputs) {
    CborWriter w = new CborWriter().writeArrayHeader(inputs.length);
    for (Transaction.Input in : inputs) {
      w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
    }
    return w.toByteArray();
  }

  private static byte[] outputsCbor(long coin) {
    byte[] address = new byte[29];
    Arrays.fill(address, (byte) 0x11);
    address[0] = (byte) 0x60;
    return new CborWriter()
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }
}
