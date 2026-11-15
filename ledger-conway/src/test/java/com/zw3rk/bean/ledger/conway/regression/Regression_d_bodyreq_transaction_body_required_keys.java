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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Regression (D-BODYREQ): {@code ConwayTx.decodeBody} had no required-key check. A body carrying
 * keys 0 and 2 but <b>no key 1</b> decoded as output-less, with {@code fee[0] = {0}} defaulting the
 * missing fee, and then passed value conservation as {@code consumed == fee} — where upstream fails
 * the decode outright.
 *
 * <h2>What the Haskell ledger requires</h2>
 *
 * The {@code transaction_body} is a {@code SparseKeyed} map whose {@code requiredFields} list is
 * checked after the map is consumed (cardano-ledger {@code a8202cd7f3}):
 *
 * <ul>
 *   <li>Shelley — {@code [(0,"inputs"),(1,"outputs"),(2,"fee"),(3,"ttl")]} ({@code
 *       eras/shelley/impl/src/Cardano/Ledger/Shelley/TxBody.hs:138-142});
 *   <li>Allegra and Mary (one shared decoder) — {@code
 *       [(0,"atbrInputs"),(1,"atbrOutputs"),(2,"atbrFee")]} ({@code
 *       eras/allegra/impl/src/Cardano/Ledger/Allegra/TxBody.hs:149-153});
 *   <li>Alonzo {@code TxBody.hs:484-490}, Babbage {@code :564-571}, Conway {@code :258-265} —
 *       {@code [(0,"inputs"),(1,"outputs"),(2,"fee")]};
 *   <li>Dijkstra {@code TxBody.hs:469-471} — {@code STopTx -> [(0,…),(1,…),(2,…)]} and {@code
 *       SSubTx -> [(0,…),(1,…)]}: a sub-transaction body has <b>no fee of its own</b>.
 * </ul>
 *
 * {@code decodeSparse} ends in {@code if all (\(key,_) -> member key used) required then pure v else
 * unusedRequiredKeys …} ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Coders.hs:552-559}); the PV-12
 * engine's equivalent is {@code decodeSparseKeyed}'s {@code "Missing required field(s): …"}. So
 * {0,1,2} is the required set for every era from Allegra on, and a strict subset of Shelley's.
 * Requiring exactly {0,1,2} is therefore safe at every protocol version bean folds.
 *
 * <p><b>It is a presence check, not a non-default check.</b> A body may carry {@code 00 80} — key 0
 * present with an empty input set — and still decode; only absence fails. Both halves are pinned
 * below.
 */
final class Regression_d_bodyreq_transaction_body_required_keys {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static CborWriter inputs(CborWriter w) {
    return w.writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0x01))
        .writeUInt(0);
  }

  private static CborWriter outputs(CborWriter w) {
    return w.writeUInt(1)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00))
        .writeUInt(900_000);
  }

  private static CborWriter fee(CborWriter w) {
    return w.writeUInt(2).writeUInt(100_000);
  }

  // ─────────────────────────── (−) each required key, missing ───────────────────────────

  /** The finding's own vector: keys 0 and 2 present, key 1 (outputs) absent. */
  @Test
  void aBodyWithNoOutputsKeyIsRejected() {
    byte[] body = fee(inputs(new CborWriter().writeMapHeader(2))).toByteArray();
    RuntimeException rejected =
        assertThrows(RuntimeException.class, () -> ConwayTx.decodeBody(body));
    assertTrue(
        rejected.getMessage().contains("outputs"),
        "the refusal must name the missing field: " + rejected.getMessage());
  }

  /** Key 0 (inputs) absent. */
  @Test
  void aBodyWithNoInputsKeyIsRejected() {
    byte[] body = fee(outputs(new CborWriter().writeMapHeader(2))).toByteArray();
    assertThrows(RuntimeException.class, () -> ConwayTx.decodeBody(body));
  }

  /** Key 2 (fee) absent — the one that used to default to 0 and understate the produced side. */
  @Test
  void aBodyWithNoFeeKeyIsRejected() {
    byte[] body = outputs(inputs(new CborWriter().writeMapHeader(2))).toByteArray();
    assertThrows(RuntimeException.class, () -> ConwayTx.decodeBody(body));
  }

  /** The empty body map — none of the three present. */
  @Test
  void anEmptyBodyIsRejected() {
    byte[] body = new CborWriter().writeMapHeader(0).toByteArray();
    assertThrows(RuntimeException.class, () -> ConwayTx.decodeBody(body));
  }

  /** The same holds on the pre-Conway value domain: Allegra onwards requires the same three. */
  @Test
  void aPreConwayBodyWithNoFeeKeyIsRejected() {
    byte[] body = outputs(inputs(new CborWriter().writeMapHeader(2))).toByteArray();
    assertThrows(RuntimeException.class, () -> ConwayTx.decodeBody(body, true));
  }

  // ─────────────────────── (+) presence, not non-default ───────────────────────

  /** All three present — the canonical shape. */
  @Test
  void theCanonicalThreeKeyBodyStillDecodes() {
    byte[] body = fee(outputs(inputs(new CborWriter().writeMapHeader(3)))).toByteArray();
    Transaction tx = assertDoesNotThrow(() -> ConwayTx.decodeBody(body));
    assertEquals(1, tx.inputs().size());
    assertEquals(1, tx.outputs().size());
    assertEquals(100_000, tx.fee());
  }

  /**
   * {@code requiredFields} is a <b>presence</b> check. An empty input set, an empty output list and
   * a zero fee are all present-and-default, and every one of them decodes upstream — a body that
   * carried {@code 00 80} would fail a "non-empty" reading of the rule but must not fail this one.
   */
  @Test
  void presentButEmptyOrZeroRequiredFieldsStillDecode() {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(0) // empty input set
            .writeUInt(1)
            .writeArrayHeader(0) // empty output list
            .writeUInt(2)
            .writeUInt(0) // zero fee
            .toByteArray();
    Transaction tx = assertDoesNotThrow(() -> ConwayTx.decodeBody(body));
    assertEquals(0, tx.inputs().size());
    assertEquals(0, tx.outputs().size());
    assertEquals(0, tx.fee());
  }

  /** A body carrying the optional keys alongside the required three still decodes. */
  @Test
  void aBodyWithOptionalKeysStillDecodes() {
    CborWriter w = new CborWriter().writeMapHeader(4);
    fee(outputs(inputs(w)));
    w.writeUInt(3).writeUInt(50_000_000); // invalid_hereafter (ttl) — optional from Allegra on
    Transaction tx = assertDoesNotThrow(() -> ConwayTx.decodeBody(w.toByteArray()));
    assertEquals(100_000, tx.fee());
  }

  /** The indefinite-length body map is accepted upstream and the check must not depend on framing. */
  @Test
  void anIndefiniteLengthBodyMapStillDecodes() {
    CborWriter w = new CborWriter().writeEncoded(new byte[] {(byte) 0xbf});
    fee(outputs(inputs(w)));
    byte[] body = w.writeBreak().toByteArray();
    Transaction tx = assertDoesNotThrow(() -> ConwayTx.decodeBody(body));
    assertEquals(100_000, tx.fee());
  }
}
