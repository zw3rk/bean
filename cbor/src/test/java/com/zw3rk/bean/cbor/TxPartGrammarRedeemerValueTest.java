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
package com.zw3rk.bean.cbor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.TxPartGrammar.Part;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * The redeemer map value {@code [data, ex_units]} is the pair instance, {@code decodeTuple 2}:
 * below decoder version 12 it is {@code decodeListLenOf 2}, definite only; from version 12 it is
 * {@code decodeRecordNamed} and takes either spelling ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:289-295} at {@code
 * a8202cd7f3}, {@code :296-302} at {@code d93c6546}). The walk enforces the rule at the decoder
 * version of every boundary, so a block, a mempool transaction and a wire transaction agree;
 * {@link TxPartGrammar#normalize} never refuses. Mirrors the shape of the dataset's {@code
 * dijkstra:redeemers} samples (hand-built bytes).
 */
final class TxPartGrammarRedeemerValueTest {

  private static final HexFormat HEX = HexFormat.of();
  // {5: {[0, 0]: <value>}}
  private static byte[] witnessSet(String value) {
    return HEX.parseHex(("a105a1820000" + value).replace(" ", ""));
  }

  private static final String INDEFINITE = "9f 00 82 01 02 ff";
  private static final String DEFINITE = "82 00 82 01 02";

  private static byte[] walk(byte[] part, int version) {
    return TxPartGrammar.readPart(new CborReader(MemorySegment.ofArray(part)), Part.WITNESS_SET, version);
  }

  @Test
  void theIndefiniteValueIsRefusedBelowVersion12() {
    byte[] ws = witnessSet(INDEFINITE);
    for (int version : new int[] {2, 7, 8, 9, 10, 11}) {
      assertThrows(TxPartGrammar.Refused.class, () -> walk(ws, version), "version " + version);
    }
  }

  @Test
  void theIndefiniteValueIsAcceptedFromVersion12() {
    byte[] ws = witnessSet(INDEFINITE);
    assertArrayEquals(ws, walk(ws, 12));
  }

  @Test
  void theDefiniteTwinIsAcceptedAtEveryVersion() {
    byte[] ws = witnessSet(DEFINITE);
    for (int version : new int[] {2, 7, 9, 11, 12}) {
      assertArrayEquals(ws, walk(ws, version), "version " + version);
    }
  }

  @Test
  void theHeaderFirstSpellingIsNotValidForTheTuple() {
    // decodeListLenOf 2 below version 12 takes no indefinite header at all, not even [_ <break>].
    byte[] ws = witnessSet("9f ff 00 82 01 02");
    assertThrows(TxPartGrammar.Refused.class, () -> walk(ws, 9));
  }

  @Test
  void normalizeNeverRefusesTheIndefiniteValue() {
    byte[] ws = witnessSet(INDEFINITE);
    assertDoesNotThrow(() -> TxPartGrammar.normalize(ws, Part.WITNESS_SET));
    assertEquals(
        ws.length,
        TxPartGrammar.normalize(ws, Part.WITNESS_SET).length,
        "the rewrite keeps the length of every item");
  }

  @Test
  void theListFormRedeemerRecordIsNotTheTuple() {
    // {5: [[_ 0, 0, 0, [1, 2]]]}: the list-form redeemer is a record of four read by
    // decodeRecordNamed; the tuple gate does not apply to it.
    byte[] ws = HEX.parseHex("a10581" + "9f00000082" + "0102ff");
    assertDoesNotThrow(() -> walk(ws, 9));
  }
}
