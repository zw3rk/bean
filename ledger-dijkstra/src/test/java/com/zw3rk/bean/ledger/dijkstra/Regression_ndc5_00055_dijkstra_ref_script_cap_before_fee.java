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
package com.zw3rk.bean.ledger.dijkstra;

import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.bodyId;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.conwayShapedBody;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.filled;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.payCred;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.tx3;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.viewOf;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.vkey;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.vkeyWitnessSet;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * NDC-5 / O1 (vectors 00055-00057), Dijkstra standalone path: the reference-script cap is reported
 * before the minimum fee. Dijkstra's LEDGER rule runs {@code validateAllRefScriptSize} on the
 * Phase2Valid arm ahead of every UTXO rule ({@code Dijkstra/Rules/Ledger.hs} :423 at {@code
 * d93c6546}), {@code feesOK} included. The tiered reference-script fee grows with the measured
 * size, so an over-cap transaction that pays an ordinary fee is also fee-short; before the reorder
 * {@code DijkstraLedgerValidator} priced it first and named {@code FeeTooSmall}.
 *
 * <p>A pure move (both were rejections): the (-) tests keep the fee rule and the accepting case.
 */
final class Regression_ndc5_00055_dijkstra_ref_script_cap_before_fee {

  private static final byte[] ADDRESS = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
  private static final byte[] PARENT_IN = filled(32, 0xA1);

  /** {@code minFeeRefScriptCostPerByte = 15}; no field 35, so Conway's 204 800 cap applies. */
  private static final ProtocolParams PP = new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ofLong(15));

  @Test
  void anOverCapTxWithAShortFeeIsReportedAsTheCap() {
    ValidationException rejected =
        assertThrows(ValidationException.class, () -> validator(204_801).validate(tx()));
    assertEquals(
        new ConwayApplyTxErr.RefScriptsSizeTooBig(204_801, 204_800),
        rejected.structuredError().orElse(null),
        "before the reorder this was FeeTooSmall: " + rejected.getMessage());
  }

  @Test
  void atTheCapAShortFeeIsStillFeeTooSmall() {
    ValidationException rejected =
        assertThrows(ValidationException.class, () -> validator(204_800).validate(tx()));
    assertInstanceOf(ConwayApplyTxErr.FeeTooSmall.class, rejected.structuredError().orElse(null));
  }

  @Test
  void aSmallScriptWithAnAmpleFeeIsAccepted() {
    assertDoesNotThrow(() -> validator(1_000).validate(tx()));
  }

  // ---- fixtures --------------------------------------------------------------------------------

  /** Spends PARENT_IN (1 000 000) into one 700 000 output with a 300 000 fee. */
  private static DijkstraTx.DecodedTransaction tx() {
    byte[] body = conwayShapedBody(PARENT_IN, 0, ADDRESS, 700_000, 300_000);
    return DijkstraTx.decodeTransaction(tx3(body, vkeyWitnessSet(vkey(), bodyId(body))));
  }

  private static DijkstraLedgerValidator validator(int refScriptBytes) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(PARENT_IN, 0),
        new UtxoEntry(1_000_000, payCred(), MultiAsset.EMPTY, refScriptBytes));
    return new DijkstraLedgerValidator(viewOf(utxo), PP);
  }
}
