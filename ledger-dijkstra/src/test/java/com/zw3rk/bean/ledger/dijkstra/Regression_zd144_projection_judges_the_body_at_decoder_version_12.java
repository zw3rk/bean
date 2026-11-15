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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection.TransactionView;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * ZD144: {@code DijkstraTransactionProjection.fromBody} projects a transaction body "at decoder
 * version 12" but {@code DijkstraTx.decodeBody} reads the body normalized, and the normalization
 * rewrites the header-first record framing ({@code 9f ff f1 ... fk}) that version 12 refuses into
 * an ordinary definite record. The refusal ({@code an indefinite record must hold its fields
 * before the break from decoder version 12}) never fired there, and the projection described a
 * body the Dijkstra decoder rejects. The projection now checks the original bytes at version 12
 * first.
 */
final class Regression_zd144_projection_judges_the_body_at_decoder_version_12 {

  private static final String HEAD =
      "a4"
          + " 00 d90102 81 82 5820"
          + " 0000000000000000000000000000000000000000000000000000000000000000 00"
          + " 01 81 82 581d60" + "00".repeat(28) + " 1a000dbba0"
          + " 02 1a000186a0"
          + " 14 81 ";

  private static final String PROPOSAL_FIELDS =
      "00 581d e1 "
          + "aa".repeat(28)
          + " 81 06 82 63 616263 5820 "
          + "33".repeat(32);

  private static byte[] body(String proposalRecord) {
    return HexFormat.of().parseHex((HEAD + proposalRecord).replace(" ", ""));
  }

  /** (−) A header-first proposal record is refused, as the version-12 decoder refuses it. */
  @Test
  void aHeaderFirstRecordIsRefused() {
    byte[] body = body("9f ff " + PROPOSAL_FIELDS);
    assertThrows(RuntimeException.class, () -> DijkstraTransactionProjection.fromBody(body, true));
  }

  /** (+) The same record, definite, projects, and the transaction id is that of the bytes. */
  @Test
  void aDefiniteRecordIsProjected() {
    byte[] body = body("84 " + PROPOSAL_FIELDS);
    TransactionView view = DijkstraTransactionProjection.fromBody(body, true);
    assertArrayEquals(Blake2b.hash256(body), view.txId());
  }

  /** (+) And so is an indefinite record that holds its fields before the break. */
  @Test
  void anIndefiniteRecordHoldingItsFieldsIsProjected() {
    byte[] body = body("9f " + PROPOSAL_FIELDS + " ff");
    TransactionView view = DijkstraTransactionProjection.fromBody(body, true);
    assertArrayEquals(Blake2b.hash256(body), view.txId());
  }
}
