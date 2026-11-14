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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.TxEnvelope;
import java.io.ByteArrayOutputStream;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * CBOR44-2 (grammar half): a post-Alonzo map-form {@code TxOut} ({@code {0: addr, 1: val, 2?:
 * datum, 3?: script_ref}}) with a repeated field key is refused by {@link TxEnvelope#read}, as
 * {@code Babbage/TxOut.hs:618-628} ({@code decodeRecordNamed} / {@code RecD}) refuses it ({@code
 * Decoder.hs:1267-1276}, {@code Coders.hs:552-571}).
 *
 * <p>(-) cases fail before the fix (silently last-wins) and pass after; (+) cases hold on both.
 */
final class Regression_cbor44_2_txout_duplicate_keys {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] cat(String... hex) {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    for (String h : hex) {
      byte[] b = HEX.parseHex(h);
      o.write(b, 0, b.length);
    }
    return o.toByteArray();
  }

  /** {@code 83 {1: [output]} a0 f6}. */
  private static byte[] tx(String output) {
    return cat("83", "a10181" + output, "a0", "f6");
  }

  private static String bytes(String contentHex) {
    int n = contentHex.length() / 2;
    String head =
        n < 24
            ? String.format("%02x", 0x40 + n)
            : n < 256 ? String.format("58%02x", n) : String.format("59%04x", n);
    return head + contentHex;
  }

  private static final String H28 = bytes("ab".repeat(28));

  /** A valid native {@code script_ref}: {@code #6.24([0, [0, h28]])}. */
  private static final String NATIVE_REF = "d818" + bytes("8200" + "8200" + H28);

  /**
   * (-) A repeated key 0 is refused at decoder versions 9 and 12, with strict-wire off (HC2): the
   * version picks upstream's engine, and both engines refuse a repeated key ({@code
   * Coders.hs:565-571} below 12, {@code Decoder.hs:1267-1276} from 12).
   */
  @Test
  void duplicateAddressKeyRefused() {
    // {0: h'00', 0: h'00', 1: 1}.
    byte[] bad = tx("a30041000041000101");
    assertTrue(!Boolean.getBoolean("cardano.bean.strict-wire.enforce"), "strict-wire is off");
    for (int version :
        new int[] {TxEnvelope.CONWAY_DECODER_VERSION, TxEnvelope.DIJKSTRA_DECODER_VERSION}) {
      CborException refused =
          assertThrows(
              CborException.class, () -> TxEnvelope.read(bad, version), "version " + version);
      assertTrue(
          refused.getMessage().contains("duplicate transaction_output key 0"),
          refused.getMessage());
    }
  }

  /** (-) HC2: every repeated key 0..3 is refused at the Conway decoder version (9). */
  @Test
  void everyDuplicateKeyRefusedAtConway() {
    String[] bad = {
      "a30041000041000101", // {0, 0, 1}
      "a300410001010102", // {0, 1, 1}
      "a202000200", // {2, 2}
      "a4004100010103" + NATIVE_REF + "0300", // {0, 1, 3, 3}
    };
    for (String output : bad) {
      byte[] tx = tx(output);
      CborException refused =
          assertThrows(
              CborException.class,
              () -> TxEnvelope.read(tx, TxEnvelope.CONWAY_DECODER_VERSION),
              output);
      assertTrue(
          refused.getMessage().contains("duplicate transaction_output key"), refused.getMessage());
    }
  }

  /** (-) A repeated key 1 is refused. */
  @Test
  void duplicateValueKeyRefused() {
    // {0: h'00', 1: 1, 1: 2}.
    byte[] bad = tx("a300410001010102");
    CborException refused = assertThrows(CborException.class, () -> TxEnvelope.read(bad));
    assertTrue(
        refused.getMessage().contains("duplicate transaction_output key 1"), refused.getMessage());
  }

  /** (-) A repeated key 2 is refused before the datum is even read. */
  @Test
  void duplicateDatumKeyRefused() {
    // {2: 0, 2: 0}: the values are plain integers the datum reader would skip.
    byte[] bad = tx("a202000200");
    CborException refused = assertThrows(CborException.class, () -> TxEnvelope.read(bad));
    assertTrue(
        refused.getMessage().contains("duplicate transaction_output key 2"), refused.getMessage());
  }

  /** (-) A repeated key 3 is refused before the second script_ref is even read. */
  @Test
  void duplicateScriptRefKeyRefused() {
    // {0: h'00', 1: 1, 3: <native ref>, 3: 0}: the first ref reads, the second key refuses.
    byte[] bad = tx("a4004100010103" + NATIVE_REF + "0300");
    CborException refused = assertThrows(CborException.class, () -> TxEnvelope.read(bad));
    assertTrue(
        refused.getMessage().contains("duplicate transaction_output key 3"), refused.getMessage());
  }

  /** (+) A duplicate-free map output still reads. */
  @Test
  void distinctKeysAccepted() {
    byte[] good = tx("a20041000101");
    assertDoesNotThrow(() -> TxEnvelope.read(good));
    assertDoesNotThrow(() -> TxEnvelope.read(good, TxEnvelope.CONWAY_DECODER_VERSION));
  }

  /** (+) The legacy array form is positional and unaffected. */
  @Test
  void legacyArrayFormAccepted() {
    byte[] legacy = tx("82410001");
    assertDoesNotThrow(() -> TxEnvelope.read(legacy));
  }
}
