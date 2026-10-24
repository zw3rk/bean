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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * CBOR44-2 (codec half): {@link ConwayOutputCodec} refuses a post-Alonzo map-form {@code TxOut}
 * with a repeated field key, as {@code Babbage/TxOut.hs:618-628} ({@code decodeRecordNamed} /
 * {@code RecD}) refuses it ({@code Decoder.hs:1267-1276}, {@code Coders.hs:552-571}).
 *
 * <p>(-) cases fail before the fix (silently last-wins) and pass after; (+) cases hold on both.
 */
final class Regression_cbor44_2_txout_duplicate_keys {

  private static final HexFormat HEX = HexFormat.of();

  private static String bytes(String contentHex) {
    int n = contentHex.length() / 2;
    String head =
        n < 24
            ? String.format("%02x", 0x40 + n)
            : n < 256 ? String.format("58%02x", n) : String.format("59%04x", n);
    return head + contentHex;
  }

  private static final String H28 = bytes("ab".repeat(28));

  private static final String H32 = bytes("ab".repeat(32));

  /** A datum hash arm: {@code [0, h32]}. */
  private static final String DATUM_HASH = "8200" + H32;

  /** A valid native {@code script_ref}: {@code #6.24([0, [0, h28]])}. */
  private static final String NATIVE_REF = "d818" + bytes("8200" + "8200" + H28);

  private static Transaction.Output decode(String outputHex) {
    byte[] raw = HEX.parseHex(outputHex);
    return ConwayOutputCodec.decodeSizedOutput(
        new CborReader(MemorySegment.ofArray(raw)), false, false);
  }

  /** (-) Each repeated key 0..3 is refused. */
  @Test
  void duplicateKeysRefused() {
    String[] bad = {
      "a30041000041000101", // {0, 0, 1}
      "a300410001010102", // {0, 1, 1}
      "a40041000101" + "02" + DATUM_HASH + "02" + DATUM_HASH, // {0, 1, 2, 2}
      "a40041000101" + "03" + NATIVE_REF + "0300", // {0, 1, 3, 3}
    };
    for (String output : bad) {
      IllegalStateException refused =
          assertThrows(IllegalStateException.class, () -> decode(output), output);
      assertTrue(
          refused.getMessage().contains("duplicate transaction_output key"), refused.getMessage());
    }
  }

  /** (+) A duplicate-free output with every field still decodes. */
  @Test
  void distinctKeysAccepted() {
    assertDoesNotThrow(() -> decode("a20041000101"));
    assertDoesNotThrow(() -> decode("a40041000101" + "02" + DATUM_HASH + "03" + NATIVE_REF));
  }

  /** (+) The legacy array form is positional and unaffected. */
  @Test
  void legacyArrayFormAccepted() {
    assertDoesNotThrow(() -> decode("82410001"));
  }
}
