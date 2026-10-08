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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.TxPartGrammar.Part;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The {@code script_ref} (output key 3) of a transaction part must hold what {@code decodeCIC
 * "Script"} reads: {@code #6.24} over a byte string, whose content is one {@code [type, script]}
 * record-sum of exactly two fields with no byte after it, decoded at the outer decoder version
 * (cardano-ledger {@code a8202cd7f3}, {@code Babbage/TxOut.hs:640, :657-660, :769-776}; {@code
 * Binary/Decoding.hs:120-126, :213-216}; {@code Alonzo/Scripts.hs:695-702, :728-759}; {@code
 * Allegra/Scripts.hs:235-245}; the Leios pin {@code d93c6546}, {@code
 * Dijkstra/Scripts.hs:291-315}). Gates: a chunked string is refused below decoder version 12
 * ({@code Decoder.hs:358-363}); native tag 6 and Plutus type 4 exist from 12. Everything else holds
 * at every version. {@link TxPartGrammar#normalize} and {@link TxPartGrammar#normalizeOutput} never
 * refuse. Every input is hand-built from the rule's shape; the dataset samples a case mirrors are
 * named in its comment.
 */
final class TxPartGrammarReferenceScriptTest {

  private static final int CONWAY = 9;
  private static final int DIJKSTRA = 12;
  private static final String ADDR = "4100";

  private static String bytes(String contentHex) {
    int n = contentHex.length() / 2;
    String head =
        n < 24
            ? String.format("%02x", 0x40 + n)
            : n < 256 ? String.format("58%02x", n) : String.format("59%04x", n);
    return head + contentHex;
  }

  private static final String H28 = bytes("ab".repeat(28));
  private static final String H27 = bytes("ab".repeat(27));
  private static final String H29 = bytes("ab".repeat(29));
  private static final String H28_CHUNKED = "5f" + H28 + "ff";

  private static String sig(String hash) {
    return "8200" + hash;
  }

  /** {@code [0, native]}. */
  private static String nativeScript(String script) {
    return "8200" + script;
  }

  /** {@code #6.24(bytes)} over the script's own encoding. */
  private static String scriptRef(String payloadHex) {
    return "d818" + bytes(payloadHex);
  }

  /** Where the {@code script_ref} sits in a part. */
  private static String inOutputList(String ref) {
    return "a10181a3" + "00" + ADDR + "0101" + "03" + ref;
  }

  private static String inCollateralReturn(String ref) {
    return "a110a3" + "00" + ADDR + "0101" + "03" + ref;
  }

  private static String inSubTransaction(String ref) {
    return "a117" + "81" + "83" + "a10181a3" + "00" + ADDR + "0101" + "03" + ref + "a0" + "f6";
  }

  private static void check(String hex, int version) {
    TxPartGrammar.check(java.util.HexFormat.of().parseHex(hex), Part.BODY, version);
  }

  private static final Map<String, String> REFUSED_AT_EVERY_VERSION = new LinkedHashMap<>();
  private static final Map<String, String> REFUSED_BELOW_12 = new LinkedHashMap<>();
  private static final Map<String, String> ACCEPTED_AT_EVERY_VERSION = new LinkedHashMap<>();
  private static final Map<String, String> ACCEPTED_FROM_12 = new LinkedHashMap<>();

  static {
    // conway:script/invalid-zap-1/00015-b778f6a7b1b43d46 (a key hash of 27 bytes)
    REFUSED_AT_EVERY_VERSION.put("key hash of 27 bytes", nativeScript(sig(H27)));
    REFUSED_AT_EVERY_VERSION.put("key hash of 29 bytes", nativeScript(sig(H29)));
    REFUSED_AT_EVERY_VERSION.put("key hash that is not bytes", nativeScript("820000"));
    // conway:script/invalid-zap-1/00002-fbd8117af7ce6d85 (a slot that is #2(bytes))
    REFUSED_AT_EVERY_VERSION.put("slot that is a bignum", nativeScript("8204c24101"));
    REFUSED_AT_EVERY_VERSION.put("slot that is text", nativeScript("82046161"));
    REFUSED_AT_EVERY_VERSION.put(
        "key hash of 27 bytes below all-of", nativeScript(allOf(sig(H27))));
    REFUSED_AT_EVERY_VERSION.put(
        "slot that is a bignum below any-of", nativeScript("8202" + "81" + "8204c24101"));
    REFUSED_AT_EVERY_VERSION.put("unknown native tag 7", nativeScript("820700"));
    REFUSED_AT_EVERY_VERSION.put(
        "signature record of three fields", nativeScript("83" + "00" + H28 + "00"));
    // Not in the corpus: shapes the source refuses.
    REFUSED_AT_EVERY_VERSION.put("unknown script type 9", "8209" + "00");
    REFUSED_AT_EVERY_VERSION.put("script record of three fields", "83" + "00" + sig(H28) + "00");
    REFUSED_AT_EVERY_VERSION.put("script record of one field", "8100");
    REFUSED_AT_EVERY_VERSION.put("a byte after the script", nativeScript(sig(H28)) + "00");
    REFUSED_AT_EVERY_VERSION.put("a payload that is not an array", "01");
    REFUSED_AT_EVERY_VERSION.put("an empty payload", "");
    REFUSED_AT_EVERY_VERSION.put("a Plutus script that is not bytes", "8201" + "00");
    REFUSED_AT_EVERY_VERSION.put("a native script that is bytes", "8200" + bytes("00"));
    REFUSED_AT_EVERY_VERSION.put("an indefinite record that is not closed", "9f00" + sig(H28));
    REFUSED_AT_EVERY_VERSION.put(
        "an indefinite record of three fields", "9f00" + sig(H28) + "00ff");

    // conway:script/invalid-zap-0/00001-51910226a8a27256 (a chunked key hash)
    REFUSED_BELOW_12.put("chunked key hash", nativeScript(sig(H28_CHUNKED)));
    REFUSED_BELOW_12.put("chunked Plutus script", "8201" + "5f4101ff");
    REFUSED_BELOW_12.put("Plutus V4", "8204" + bytes("01"));
    REFUSED_BELOW_12.put("guard script", nativeScript("8206" + "8200" + H28));

    ACCEPTED_AT_EVERY_VERSION.put("key signature", nativeScript(sig(H28)));
    ACCEPTED_AT_EVERY_VERSION.put("Plutus V1", "8201" + bytes("4e4d01000033222220051200120011"));
    ACCEPTED_AT_EVERY_VERSION.put("Plutus V2", "8202" + bytes("01"));
    ACCEPTED_AT_EVERY_VERSION.put("Plutus V3", "8203" + bytes("01"));
    // conway:script/valid/00001-0f57198c33cb0b9b (the outer record is indefinite)
    ACCEPTED_AT_EVERY_VERSION.put("indefinite outer record", "9f00" + sig(H28) + "ff");
    ACCEPTED_AT_EVERY_VERSION.put("slot", nativeScript("820410"));
    ACCEPTED_AT_EVERY_VERSION.put("slot, max", nativeScript("82051bffffffffffffffff"));
    ACCEPTED_AT_EVERY_VERSION.put("all-of two", nativeScript(allOf(sig(H28), sig(H28))));
    ACCEPTED_AT_EVERY_VERSION.put(
        "all-of with an indefinite signature record",
        nativeScript("8201" + "82" + "9f00" + H28 + "ff" + sig(H28)));
    ACCEPTED_AT_EVERY_VERSION.put(
        "all-of with an indefinite list",
        nativeScript("8201" + "9f" + "9f00" + H28 + "ff" + sig(H28) + "ff"));
    ACCEPTED_AT_EVERY_VERSION.put(
        "m-of-n", nativeScript("8303" + "02" + "82" + sig(H28) + sig(H28)));
    ACCEPTED_AT_EVERY_VERSION.put("empty any-of", nativeScript("820280"));

    ACCEPTED_FROM_12.put("chunked key hash", nativeScript(sig(H28_CHUNKED)));
    ACCEPTED_FROM_12.put("chunked Plutus script", "8201" + "5f4101ff");
    ACCEPTED_FROM_12.put("Plutus V4", "8204" + bytes("01"));
    ACCEPTED_FROM_12.put("guard script, key credential", nativeScript("8206" + "8200" + H28));
    ACCEPTED_FROM_12.put("guard script, script credential", nativeScript("8206" + "8201" + H28));
  }

  /** {@code [1, [scripts]]}: the given scripts in a definite list. */
  private static String allOf(String... scripts) {
    return "8201" + String.format("%02x", 0x80 + scripts.length) + String.join("", scripts);
  }

  private static Map<String, String> positions(String ref) {
    Map<String, String> m = new LinkedHashMap<>();
    m.put("output list", inOutputList(ref));
    m.put("collateral return", inCollateralReturn(ref));
    return m;
  }

  /** The minus cases: red before the gate. */
  @Test
  void aReferenceScriptTheLedgerDecoderRefusesIsRefusedAtEveryVersionInEveryPosition() {
    for (int version : new int[] {CONWAY, DIJKSTRA}) {
      for (Map.Entry<String, String> s : REFUSED_AT_EVERY_VERSION.entrySet()) {
        for (Map.Entry<String, String> p : positions(scriptRef(s.getValue())).entrySet()) {
          assertThrows(
              CborException.class,
              () -> check(p.getValue(), version),
              s.getKey() + " / " + p.getKey() + " / version " + version);
        }
        assertThrows(
            CborException.class,
            () -> check(inSubTransaction(scriptRef(s.getValue())), DIJKSTRA),
            s.getKey() + " / sub-transaction");
      }
    }
  }

  /** The version-dependent minus cases: refused below decoder version 12, accepted from it. */
  @Test
  void aFormThatExistsFromDecoderVersion12IsRefusedBelow() {
    for (Map.Entry<String, String> s : REFUSED_BELOW_12.entrySet()) {
      for (Map.Entry<String, String> p : positions(scriptRef(s.getValue())).entrySet()) {
        assertThrows(
            CborException.class,
            () -> check(p.getValue(), CONWAY),
            s.getKey() + " / " + p.getKey());
      }
    }
    for (Map.Entry<String, String> s : ACCEPTED_FROM_12.entrySet()) {
      for (Map.Entry<String, String> p : positions(scriptRef(s.getValue())).entrySet()) {
        assertDoesNotThrow(
            () -> check(p.getValue(), DIJKSTRA), s.getKey() + " / " + p.getKey() + " / 12");
      }
      assertDoesNotThrow(
          () -> check(inSubTransaction(scriptRef(s.getValue())), DIJKSTRA),
          s.getKey() + " / sub-transaction");
    }
  }

  /** The plus cases: the valid neighbours, green before the gate and after it. */
  @Test
  void aValidReferenceScriptIsAcceptedAtEveryVersionInEveryPosition() {
    for (int version : new int[] {CONWAY, DIJKSTRA}) {
      for (Map.Entry<String, String> s : ACCEPTED_AT_EVERY_VERSION.entrySet()) {
        for (Map.Entry<String, String> p : positions(scriptRef(s.getValue())).entrySet()) {
          assertDoesNotThrow(
              () -> check(p.getValue(), version),
              s.getKey() + " / " + p.getKey() + " / version " + version);
        }
      }
    }
  }

  /**
   * The wrapper is {@code decodeNestedCborBytes}: tag 24 over a byte string, the string definite
   * below decoder version 12 ({@code Binary/Decoding.hs:213-216, :238-239}).
   */
  @Test
  void theHashWrapperIsTag24OverABytestringDefiniteBelow12() {
    String script = nativeScript(sig(H28));
    String chunked = "d818" + "5f" + bytes(script) + "ff";
    assertThrows(CborException.class, () -> check(inOutputList(chunked), CONWAY));
    assertDoesNotThrow(() -> check(inOutputList(chunked), DIJKSTRA));
    String[] notTheWrapper = {
      bytes(script), // no tag
      "d819" + bytes(script), // tag 25
      "d818" + script, // tag 24 over the script itself, not over a byte string
      "d81800" // tag 24 over an integer
    };
    for (String ref : notTheWrapper) {
      for (int version : new int[] {CONWAY, DIJKSTRA}) {
        assertThrows(CborException.class, () -> check(inOutputList(ref), version), ref);
      }
    }
  }

  /** Reading stored bytes never refuses. */
  @Test
  void normalizeNeverRefusesAReferenceScript() {
    for (Map.Entry<String, String> s : REFUSED_AT_EVERY_VERSION.entrySet()) {
      byte[] out =
          java.util.HexFormat.of()
              .parseHex("a3" + "00" + ADDR + "0101" + "03" + scriptRef(s.getValue()));
      assertDoesNotThrow(() -> TxPartGrammar.normalizeOutput(out), s.getKey());
      byte[] body = java.util.HexFormat.of().parseHex(inOutputList(scriptRef(s.getValue())));
      assertDoesNotThrow(() -> TxPartGrammar.normalize(body, Part.BODY), s.getKey());
    }
  }
}
