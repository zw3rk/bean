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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * WS51 L1: the Dijkstra <b>non-segregated</b> ranking-block follow path ({@link
 * ConwayShapedBody#of}, reached from {@code NodeFollower} and {@code MultiPeerBranchLedgerGate})
 * decoded every transaction's witness set at a fixed major 9 ({@code ConwayBlockBody.pair}), so the
 * PV 12 list-redeemer refusal ({@code ConwayTx.decodeWitnessSet}'s {@code protocolMajor >= 12}
 * check) never applied on this path, although a non-segregated body only exists on a Dijkstra tip —
 * which IS enacted major 12 (upstream pins each era's range, {@code
 * Cardano/Ledger/Internal/Definition/Era.hs}: {@code ProtVerLow DijkstraEra = 12 = ProtVerHigh}).
 *
 * <p>This makes the follow path stricter only in the sense of <b>matching the network</b>: upstream
 * refuses to even deserialise a Dijkstra block containing a list-form redeemer ({@code
 * Alonzo/TxWits.hs:552-563}, cited alongside {@link
 * com.zw3rk.bean.ledger.conway.regression.Regression_ws51_m3_tag258_redeemer_list_refused}),
 * so a stock node could never produce one — this only stops bean from adopting a block a malicious
 * leader forged and bean's own (equally lenient) decoder would otherwise accept, i.e. it closes a
 * self-fork, not a false reject of real network traffic.
 */
final class Regression_ws51_l1_dijkstra_ranking_block_refuses_pv12_list_redeemers {

  @Test
  void nonSegregatedFollowPathRefusesAListFormRedeemerTransaction() {
    // Owner's ruling, 2026-10-13: the block is refused as a block, not kept with the transaction
    // undecoded. No Dijkstra decoder is armed in this module, so the Conway refusal stands.
    IllegalStateException refused =
        org.junit.jupiter.api.Assertions.assertThrows(
            IllegalStateException.class,
            () -> ConwayShapedBody.of(dijkstraView(listRedeemerWitnessSet())),
            "a non-segregated Dijkstra block carrying a list-form redeemer must be refused — it is"
                + " enacted major 12 by era, and upstream cannot even deserialise the block");
    org.junit.jupiter.api.Assertions.assertTrue(
        refused.getMessage().contains("List encoding of redeemers"), refused.getMessage());
  }

  @Test
  void nonSegregatedFollowPathStillDecodesAnOrdinaryTransaction() {
    ConwayBlockBody decoded = ConwayShapedBody.of(dijkstraView(emptyWitnessSet()));
    assertEquals(1, decoded.transactions().size());
    assertTrue(
        decoded.transactions().get(0).decoded(),
        "an ordinary (redeemer-free) transaction must still decode — not stricter than upstream");
  }

  // ---- fixtures -----------------------------------------------------------------------------

  private static BlockView dijkstraView(byte[] witnessSet) {
    byte[] nonSegregatedBody = nonSegregatedBodyWithOneTransaction(txBody(), witnessSet);
    return new BlockView(
        BlockView.DIJKSTRA_BLOCK, null, new byte[0], List.of(nonSegregatedBody), new byte[0]);
  }

  /** {@code [invalid_transactions/nil, [transaction], leios_certificate/nil, peras_cert/nil]}. */
  private static byte[] nonSegregatedBodyWithOneTransaction(byte[] body, byte[] wits) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeNull() // invalid_transactions
        .writeArrayHeader(1) // one transaction
        .writeArrayHeader(3) // [transaction_body, transaction_witness_set, auxiliary_data/nil]
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeNull()
        .writeNull() // leios_certificate
        .writeNull() // peras_certificate
        .toByteArray();
  }

  /** A minimal, decodable Conway transaction body (one input, one output, a fee). */
  private static byte[] txBody() {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0x01))
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00))
        .writeUInt(1)
        .writeUInt(1_000_000)
        .writeUInt(2)
        .writeUInt(170_000)
        .toByteArray();
  }

  /** {@code witness_set} = {5: [[tag=0, index=0, data=I0, ex_units=[1,1]]]} — the legacy list. */
  private static byte[] listRedeemerWitnessSet() {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(5)
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeUInt(1)
        .toByteArray();
  }

  private static byte[] emptyWitnessSet() {
    return new CborWriter().writeMapHeader(0).toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
