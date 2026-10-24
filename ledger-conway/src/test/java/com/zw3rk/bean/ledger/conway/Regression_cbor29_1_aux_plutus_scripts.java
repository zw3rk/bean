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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.TxEnvelope;
import java.io.ByteArrayOutputStream;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * CBOR29-1 (codec half): {@link ConwayTx#requireValidMetadata} refuses a tag-259 auxiliary-data
 * entry under a Plutus script key ({@code 2..5}) that is not a list of byte strings ({@code
 * [PlutusBinary]}, {@code Alonzo/TxAuxData.hs:277-321}), and {@link ConwayTx#decodeTransaction}
 * refuses the transaction carrying it end to end.
 *
 * <p>(-) cases fail before the fix (skipped) and pass after; (+) cases hold on both. The end-to-end
 * decode already refused via the envelope grammar; it pins that behaviour.
 */
final class Regression_cbor29_1_aux_plutus_scripts {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] cat(String... hex) {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    for (String h : hex) {
      byte[] b = HEX.parseHex(h);
      o.write(b, 0, b.length);
    }
    return o.toByteArray();
  }

  /** {@code #6.259({2: 42})}: a Plutus entry that is not a list. */
  private static final byte[] NON_LIST = HEX.parseHex("d90103a102182a");

  /** {@code #6.259({3: ["not-bytes"]})}: a Plutus entry holding a text string. */
  private static final byte[] NON_BYTES = HEX.parseHex("d90103a10381696e6f742d6279746573");

  /** {@code #6.259({2: [h'0102']})}: a well-formed Plutus entry. */
  private static final byte[] GOOD = HEX.parseHex("d90103a10281420102");

  /** {@code 83 a0 a0 <aux>}. */
  private static byte[] tx(byte[] aux) {
    return cat("83", "a0", "a0", HEX.formatHex(aux));
  }

  /** (-) A non-list Plutus entry is refused at every protocol major. */
  @Test
  void nonListPlutusEntryRefused() {
    for (int major : new int[] {0, 9, 12}) {
      assertThrows(
          CborException.class,
          () -> ConwayTx.requireValidMetadata(NON_LIST, major),
          "protocol major " + major);
    }
  }

  /** (-) A non-bytestring Plutus entry is refused. */
  @Test
  void nonBytesPlutusEntryRefused() {
    assertThrows(CborException.class, () -> ConwayTx.requireValidMetadata(NON_BYTES, 9));
  }

  /** (-) The transaction carrying a malformed Plutus entry does not decode. */
  @Test
  void transactionWithMalformedPlutusEntryRefused() {
    assertThrows(TxEnvelope.Malformed.class, () -> ConwayTx.decodeTransaction(tx(NON_LIST)));
    assertThrows(TxEnvelope.Malformed.class, () -> ConwayTx.decodeTransaction(tx(NON_BYTES)));
  }

  /** (+) A list of byte strings is accepted. */
  @Test
  void byteStringListAccepted() {
    for (int major : new int[] {0, 9, 12}) {
      assertDoesNotThrow(
          () -> ConwayTx.requireValidMetadata(GOOD, major), "protocol major " + major);
    }
  }
}
