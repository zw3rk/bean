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
package com.zw3rk.bean.cbor.regression;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.cbor.TxPartGrammar.Part;
import java.io.ByteArrayOutputStream;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * CBOR29-1 (grammar half): a tag-259 auxiliary-data entry under a Plutus script key ({@code 2..5})
 * must hold a list of byte strings ({@code [PlutusBinary]}, {@code Alonzo/TxAuxData.hs:277-321}),
 * as the standalone aux reader reads it. The block-part walk ({@link TxPartGrammar}) used to skip
 * such entries as opaque items, so a block carrying {@code {2: 42}} walked clean while the
 * standalone envelope reader refused it.
 *
 * <p>(-) cases fail before the fix (skipped as an opaque item) and pass after; (+) cases hold on
 * both.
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

  /** {@code 83 a0 a0 <aux>}: an empty body and witness set around the aux item. */
  private static byte[] tx(String aux) {
    return cat("83", "a0", "a0", aux);
  }

  /** {@code #6.259({2: 42})}: a Plutus entry that is not a list. */
  private static final String NON_LIST = "d90103a102182a";

  /** {@code #6.259({3: ["not-bytes"]})}: a Plutus entry holding a text string. */
  private static final String NON_BYTES = "d90103a10381696e6f742d6279746573";

  /** {@code #6.259({2: [h'0102']})}: a well-formed Plutus entry. */
  private static final String GOOD = "d90103a10281420102";

  private static void checkAux(String aux, int version) {
    TxPartGrammar.check(HEX.parseHex(aux), Part.AUXILIARY_DATA, version);
  }

  /** (-) A non-list Plutus entry is refused on the block path at versions 9 and 12. */
  @Test
  void nonListPlutusEntryRefused() {
    for (int version :
        new int[] {TxEnvelope.CONWAY_DECODER_VERSION, TxEnvelope.DIJKSTRA_DECODER_VERSION}) {
      assertThrows(CborException.class, () -> checkAux(NON_LIST, version), "version " + version);
    }
  }

  /** (-) A non-bytestring Plutus entry is refused on the block path. */
  @Test
  void nonBytesPlutusEntryRefused() {
    assertThrows(
        CborException.class, () -> checkAux(NON_BYTES, TxEnvelope.DIJKSTRA_DECODER_VERSION));
  }

  /** (+) The standalone envelope reader refuses both shapes too (end to end). */
  @Test
  void envelopeRefusesBothShapes() {
    for (String aux : new String[] {NON_LIST, NON_BYTES}) {
      TxEnvelope.Malformed refused =
          assertThrows(TxEnvelope.Malformed.class, () -> TxEnvelope.read(tx(aux)));
      assertEquals(TxEnvelope.Defect.AUX_NOT_DATA, refused.defect());
    }
  }

  /** (+) A list of byte strings is accepted on both paths at both versions. */
  @Test
  void byteStringListAccepted() {
    byte[] good = tx(GOOD);
    assertDoesNotThrow(() -> TxEnvelope.read(good));
    assertDoesNotThrow(() -> TxEnvelope.read(good, TxEnvelope.CONWAY_DECODER_VERSION));
    assertDoesNotThrow(() -> checkAux(GOOD, TxEnvelope.CONWAY_DECODER_VERSION));
    assertDoesNotThrow(() -> checkAux(GOOD, TxEnvelope.DIJKSTRA_DECODER_VERSION));
  }
}
