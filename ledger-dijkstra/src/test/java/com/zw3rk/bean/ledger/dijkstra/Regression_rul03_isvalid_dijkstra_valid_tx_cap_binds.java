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
 * <b>RUL-03-ISVALID</b>, Dijkstra positive half. Gating the block-path reference-script cap on the
 * chain's {@code is_valid} must not loosen the Dijkstra validator: every transaction it judges is
 * phase-2-valid by construction ({@link DijkstraTx} admits only {@code is_valid == true} and
 * normalizes the flag away), so upstream's {@code Dijkstra/Rules/Ledger.hs:419-423}
 *
 * <pre>{@code
 * if tx ^. isPhase2ValidTxL == Phase2Valid
 *   then do
 *     ...
 *     runTest $ validateAllRefScriptSize pp originalUtxo tx
 * }</pre>
 *
 * always takes the checking arm here. A single-level transaction over the cap is rejected, under
 * Conway's constant and under a governed {@code maxRefScriptSizePerTx}.
 */
final class Regression_rul03_isvalid_dijkstra_valid_tx_cap_binds {

  private static final byte[] ADDRESS = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
  private static final byte[] PARENT_IN = filled(32, 0xA1);

  /** No field 35 in the array: the Conway constant 204 800 applies. */
  private static final ProtocolParams CONWAY_SHAPED = new ProtocolParams(0, 0);

  private static final long GOVERNED_CAP = 100_000L;

  /** A Dijkstra-shaped parameter set with a lowered governed cap. */
  private static final ProtocolParams GOVERNED =
      new ProtocolParams(
          0,
          0,
          0,
          0,
          0,
          0,
          Ratio.ZERO,
          0,
          0,
          0,
          0,
          0,
          0,
          null,
          Ratio.ZERO,
          Ratio.ZERO,
          0,
          0,
          0,
          0,
          0,
          GOVERNED_CAP);

  @Test
  void aValidSingleLevelTxOverTheConwayCapIsRejected() {
    ValidationException rejected =
        assertThrows(
            ValidationException.class, () -> validator(CONWAY_SHAPED, 204_801).validate(tx()));
    assertEquals(
        new ConwayApplyTxErr.RefScriptsSizeTooBig(204_801, 204_800),
        rejected.structuredError().orElse(null),
        rejected.getMessage());
  }

  @Test
  void aValidSingleLevelTxOverTheGovernedCapIsRejected() {
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> validator(GOVERNED, (int) GOVERNED_CAP + 1).validate(tx()));
    assertEquals(
        new ConwayApplyTxErr.RefScriptsSizeTooBig(GOVERNED_CAP + 1, GOVERNED_CAP),
        rejected.structuredError().orElse(null),
        rejected.getMessage());
  }

  @Test
  void aValidSingleLevelTxAtTheGovernedCapIsAccepted() {
    assertDoesNotThrow(() -> validator(GOVERNED, (int) GOVERNED_CAP).validate(tx()));
  }

  // ---- fixtures --------------------------------------------------------------------------------

  /** Spends PARENT_IN (1 000 000) into one 700 000 output with a 300 000 fee. */
  private static DijkstraTx.DecodedTransaction tx() {
    byte[] body = conwayShapedBody(PARENT_IN, 0, ADDRESS, 700_000, 300_000);
    return DijkstraTx.decodeTransaction(tx3(body, vkeyWitnessSet(vkey(), bodyId(body))));
  }

  private static DijkstraLedgerValidator validator(ProtocolParams pp, int refScriptBytes) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(PARENT_IN, 0),
        new UtxoEntry(1_000_000, payCred(), MultiAsset.EMPTY, refScriptBytes));
    return new DijkstraLedgerValidator(viewOf(utxo), pp);
  }
}
