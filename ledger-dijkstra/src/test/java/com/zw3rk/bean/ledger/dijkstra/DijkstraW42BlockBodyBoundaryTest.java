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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * The W42 3-field block-body boundary: a {@code block_body} is a definite or indefinite 3-element
 * array {@code [transactions, leios_certificate / nil, peras_certificate / nil]} whose transactions
 * are 4-element {@code block_transaction}s {@code [body, witness_set, auxiliary_data / nil,
 * is_valid]}. Extra or missing elements, a misplaced or missing break, and a transaction of the
 * wrong arity are refused; decoded parts stay verbatim slices of the body.
 */
final class DijkstraW42BlockBodyBoundaryTest {

  private static final TxLevelProjection DIJKSTRA = DijkstraTxLevels.INSTANCE;

  /** {@code {0: [], 1: [], 2: 0}}: no inputs, no outputs, zero fee. */
  private static final String MIN_BODY = "a3 00 80 01 80 02 00";

  private static byte[] hex(String spaced) {
    return HexFormat.of().parseHex(spaced.replace(" ", ""));
  }

  private static ConwayBlockBody decode(String body) {
    return ConwayBlockBody.decodeNonSegregated(hex(body), 12, DIJKSTRA);
  }

  /** {@code [body, witness_set, nil, true]}. */
  private static String blockTransaction(String body, String witnessSet) {
    return "84 " + body + " " + witnessSet + " f6 f5";
  }

  /** A 3-field body carrying {@code txs} (already-encoded items) in definite form. */
  private static String definiteBody(String txs) {
    return "83 " + txs + " f6 f6";
  }

  /** (+) A definite empty 3-field body decodes with no transactions. */
  @Test
  void definiteEmptyThreeFieldBodyDecodes() {
    assertTrue(decode(definiteBody("80")).transactions().isEmpty());
  }

  /** (+) An indefinite empty 3-field body decodes with no transactions. */
  @Test
  void indefiniteEmptyThreeFieldBodyDecodes() {
    ConwayBlockBody decoded = decode("9f 80 f6 f6 ff");
    assertTrue(decoded.transactions().isEmpty());
  }

  /** (+) A definite 3-field body with one transaction decodes and keeps verbatim slices. */
  @Test
  void definiteThreeFieldBodyWithOneTransactionDecodes() {
    String tx = blockTransaction(MIN_BODY, "a0");
    ConwayBlockBody decoded = decode(definiteBody("81 " + tx));
    assertEquals(1, decoded.transactions().size());
    ConwayBlockBody.BlockTransaction only = decoded.transactions().get(0);
    assertArrayEquals(hex(MIN_BODY), only.bodyBytes());
    assertArrayEquals(hex("a0"), only.witnessBytes());
    assertNull(only.auxBytes());
    assertTrue(only.valid());
  }

  /** (+) An indefinite 3-field body with one indefinite transaction decodes. */
  @Test
  void indefiniteThreeFieldBodyWithOneIndefiniteTransactionDecodes() {
    String tx = "9f " + MIN_BODY + " a0 f6 f5 ff";
    ConwayBlockBody decoded = decode("9f 81 " + tx + " f6 f6 ff");
    assertEquals(1, decoded.transactions().size());
    assertArrayEquals(hex(MIN_BODY), decoded.transactions().get(0).bodyBytes());
  }

  /** (-) A 2-element body is refused (missing certificates). */
  @Test
  void twoFieldBodyIsRefused() {
    assertThrows(RuntimeException.class, () -> decode("82 80 f6"));
  }

  /** (-) A 5-element body is refused (extra element). */
  @Test
  void fiveFieldBodyIsRefused() {
    assertThrows(RuntimeException.class, () -> decode("85 80 f6 f6 f6 f6"));
  }

  /** (-) An indefinite body without its closing break is refused. */
  @Test
  void indefiniteBodyWithoutBreakIsRefused() {
    assertThrows(RuntimeException.class, () -> decode("9f 80 f6 f6"));
  }

  /** (-) A break before the third field ends the body early and the rest is refused. */
  @Test
  void misplacedBreakIsRefused() {
    assertThrows(RuntimeException.class, () -> decode("9f 80 f6 ff f6"));
  }

  /** (-) A 5-element transaction inside a 3-field body is refused. */
  @Test
  void blockTransactionWithAnExtraElementIsRefused() {
    String tx = "85 " + MIN_BODY + " a0 f6 f5 00";
    assertThrows(RuntimeException.class, () -> decode(definiteBody("81 " + tx)));
  }

  /** (-) A 3-element mempool transaction inside a 3-field body is refused. */
  @Test
  void mempoolShapedTransactionInsideABlockBodyIsRefused() {
    String tx = "83 " + MIN_BODY + " a0 f6";
    assertThrows(RuntimeException.class, () -> decode(definiteBody("81 " + tx)));
  }

  /** (-) An indefinite transaction without its break is refused. */
  @Test
  void indefiniteTransactionWithoutBreakIsRefused() {
    String tx = "9f " + MIN_BODY + " a0 f6 f5";
    assertThrows(RuntimeException.class, () -> decode(definiteBody("81 " + tx)));
  }
}
