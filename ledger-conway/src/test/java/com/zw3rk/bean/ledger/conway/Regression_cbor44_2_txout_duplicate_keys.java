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

  /** An address upstream reads: enterprise, key payment credential (the output decoder checks it). */
  private static final String ADDR = bytes("61" + "ab".repeat(28));

  private static final String H32 = bytes("ab".repeat(32));

  /** A datum hash arm: {@code [0, h32]}. */
  private static final String DATUM_HASH = "8200" + H32;

  /** A valid native {@code script_ref}: {@code #6.24([0, [0, h28]])}. */
  private static final String NATIVE_REF = "d818" + bytes("8200" + "8200" + H28);

  private static Transaction.Output decode(String outputHex) {
    return decode(outputHex, false);
  }

  /**
   * {@code allowEmptyMultiAssetTop} is the codec's decoder-version switch: {@code false} from
   * decoder version 12, {@code true} for Conway (9..11).
   */
  private static Transaction.Output decode(String outputHex, boolean conway) {
    byte[] raw = HEX.parseHex(outputHex);
    return ConwayOutputCodec.decodeSizedOutput(
        new CborReader(MemorySegment.ofArray(raw)), false, conway);
  }

  /**
   * (-) HC2: the same repeated keys are refused at Conway with strict-wire off. The decoder version
   * picks upstream's engine, not the strictness: the Coders {@code SparseKeyed} engine below 12
   * refuses a repeated key unconditionally ({@code Coders.hs:565-571} at {@code a8202cd7f3} and
   * {@code cardano-ledger-conway-1.22.1.0}).
   */
  @Test
  void duplicateKeysRefusedAtConway() {
    assertTrue(!StrictWireValidation.enforcementConfigured(), "strict-wire is off");
    for (String output : BAD) {
      IllegalStateException refused =
          assertThrows(IllegalStateException.class, () -> decode(output, true), output);
      assertTrue(
          refused.getMessage().contains("duplicate transaction_output key"), refused.getMessage());
    }
    // ...and a whole Conway transaction carrying one is refused on the wire at every Conway major.
    byte[] body = HEX.parseHex("a300800181" + BAD[0] + "0200");
    byte[] tx = HEX.parseHex("84" + HEX.formatHex(body) + "a0f5f6");
    for (int major : new int[] {9, 10, 11}) {
      assertThrows(
          RuntimeException.class, () -> ConwayTx.decodeTransaction(tx, major), "major " + major);
    }
  }

  private static final String[] BAD = {
    "a300" + ADDR + "00" + ADDR + "0101", // {0, 0, 1}
    "a300" + ADDR + "01010102", // {0, 1, 1}
    "a400" + ADDR + "0101" + "02" + DATUM_HASH + "02" + DATUM_HASH, // {0, 1, 2, 2}
    "a400" + ADDR + "0101" + "03" + NATIVE_REF + "0300", // {0, 1, 3, 3}
  };

  /** (+) At rest (a stored output bean already holds) a repeated key is still read. */
  @Test
  void storedOutputsAreReadAsHeld() {
    // {0: <enterprise address>, 1: 1, 1: 2}.
    String stored = "a300" + bytes("61" + "2a".repeat(28)) + "01010102";
    assertDoesNotThrow(() -> ConwayOutputCodec.decodeTxOutEntry(HEX.parseHex(stored)));
  }

  /** (-) Each repeated key 0..3 is refused. */
  @Test
  void duplicateKeysRefused() {
    String[] bad = {
      "a300" + ADDR + "00" + ADDR + "0101", // {0, 0, 1}
      "a300" + ADDR + "01010102", // {0, 1, 1}
      "a400" + ADDR + "0101" + "02" + DATUM_HASH + "02" + DATUM_HASH, // {0, 1, 2, 2}
      "a400" + ADDR + "0101" + "03" + NATIVE_REF + "0300", // {0, 1, 3, 3}
    };
    for (String output : bad) {
      IllegalStateException refused =
          assertThrows(IllegalStateException.class, () -> decode(output), output);
      assertTrue(
          refused.getMessage().contains("duplicate transaction_output key"), refused.getMessage());
    }
  }

  /** (+) A duplicate-free output with every field still decodes, at both decoder versions. */
  @Test
  void distinctKeysAccepted() {
    for (boolean conway : new boolean[] {false, true}) {
      assertDoesNotThrow(() -> decode("a200" + ADDR + "0101", conway));
      assertDoesNotThrow(
          () -> decode("a400" + ADDR + "0101" + "02" + DATUM_HASH + "03" + NATIVE_REF, conway));
    }
  }

  /** (+) The legacy array form is positional and unaffected. */
  @Test
  void legacyArrayFormAccepted() {
    assertDoesNotThrow(() -> decode("82" + ADDR + "01"));
  }
}
