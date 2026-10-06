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

import static com.zw3rk.bean.ledger.conway.IndefHex.h32;
import static com.zw3rk.bean.ledger.conway.IndefHex.hex;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.crypto.Blake2b;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * CBD T2-B, inputs: a {@code transaction_input = [tx_id, index]} may be written as an
 * indefinite-length array. cardano-ledger reads it with {@code decodeRecordNamed "TxIn" (const 2)}
 * ({@code libs/cardano-ledger-core/src/Cardano/Ledger/TxIn.hs:126-131} at {@code a8202cd7f3}),
 * which accepts both spellings at every decoder version ({@code Decoder.hs:644-658}). Mirrors
 * dataset sample {@code conway:transaction_input/valid/00004-9de5383c16eeb192} (id only; the bytes
 * here are hand-built).
 */
class ConwayIndefiniteInputsTest {

  private static final String ID = h32("ab");

  private static String body(String inputs) {
    return IndefHex.body(0, inputs, "80", "");
  }

  @Test
  void indefiniteInputIsDecodedAndTheTransactionIdStaysOverTheVerbatimBytes() {
    byte[] body = hex(body("81 9f " + ID + " 00 ff"));
    Transaction tx = ConwayTx.decodeBody(body);
    assertEquals(1, tx.inputs().size());
    assertArrayEquals(hex(ID.substring(4)), tx.inputs().get(0).txId());
    assertEquals(0, tx.inputs().get(0).index());
    assertArrayEquals(Blake2b.hash256(body), tx.txId());
  }

  @Test
  void definiteTwinStillDecodesToTheSameInput() {
    Transaction tx = ConwayTx.decodeBody(hex(body("81 82 " + ID + " 00")));
    assertEquals(1, tx.inputs().size());
    assertEquals(0, tx.inputs().get(0).index());
  }

  @Test
  void indefiniteInputFollowedByASecondInputKeepsBoth() {
    Transaction tx =
        ConwayTx.decodeBody(hex(body("82 9f " + ID + " 00 ff 82 " + h32("cd") + " 01")));
    assertEquals(2, tx.inputs().size());
    assertEquals(1, tx.inputs().get(1).index());
  }

  @Test
  void indefiniteInputWithAnExcessTermIsRefused() {
    // decodeRecordNamed: "Excess terms in array".
    assertThrows(
        RuntimeException.class, () -> ConwayTx.decodeBody(hex(body("81 9f " + ID + " 00 00 ff"))));
  }

  @Test
  void replayProjectionReadsTheIndefiniteInputToo() {
    byte[] body = hex(body("81 9f " + ID + " 00 ff"));
    List<Transaction.Input> inputs = ConwayTx.bodyInputs(body, 0);
    assertEquals(1, inputs.size());
    assertEquals(0, inputs.get(0).index());
  }

  @Test
  void replayProjectionKeepsAnInputThatFollowsAnIndefiniteOne() {
    byte[] body = hex(body("82 9f " + ID + " 00 ff 82 " + h32("cd") + " 01"));
    List<Transaction.Input> inputs = ConwayTx.bodyInputs(body, 0);
    assertEquals(2, inputs.size());
    assertEquals(1, inputs.get(1).index());
  }
}
