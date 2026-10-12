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
import java.io.ByteArrayOutputStream;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The {@code update} of a parameter-change proposal is typed by the grammar walk as {@code DecCBOR
 * (PParamsUpdate era)} types it ({@code libs/cardano-ledger-core/src/Cardano/Ledger/Core/
 * PParams.hs:262-298} at {@code a8202cd7f3}), at the era's decoder version: Conway 9, Dijkstra 12.
 * Every input is hand-built from the shape of the rule; each minus case names the dataset sample
 * whose mutation kind it mirrors (a sample id is not data).
 */
final class TxPartGrammarParameterUpdateTest {

  private static final int CONWAY = 9;
  private static final int DIJKSTRA = 12;

  /** {@code #6.30([1, 2])}. */
  private static final String R12 = "d81e820102";

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s.replace(" ", ""));
  }

  private static byte[] cat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] p : parts) {
      out.write(p, 0, p.length);
    }
    return out.toByteArray();
  }

  /** {@code {0: [], 1: [], 2: 0, 20: [[0, account, [0, nil, update, nil], ["", h32]]]}}. */
  private static byte[] body(byte[] update) {
    return cat(
        hex("a4 0080 0180 0200 14 81 84 00"),
        cat(hex("581d e0"), new byte[28]),
        cat(hex("84 00 f6"), update, hex("f6")),
        cat(hex("82 60 5820"), new byte[32]));
  }

  private static boolean refused(String update, int version) {
    try {
      TxPartGrammar.check(body(hex(update)), Part.BODY, version);
      return false;
    } catch (CborException refusal) {
      return true;
    }
  }

  private static void assertAll(Map<String, String> cases, int version, boolean wantRefused) {
    for (Map.Entry<String, String> c : cases.entrySet()) {
      org.junit.jupiter.api.Assertions.assertEquals(
          wantRefused,
          refused(c.getValue(), version),
          (wantRefused ? "must be refused" : "must be accepted")
              + " at v"
              + version
              + ": "
              + c.getKey());
    }
  }

  /** Updates upstream refuses at decoder version 9 (Conway). */
  private static Map<String, String> minus9() {
    Map<String, String> m = new LinkedHashMap<>();
    // protocol_param_update/invalid-zap-2/00069-cdccd99e8cd095ba: a text in a word field
    m.put("key 5 is a text string", "a1 05 6161");
    m.put("key 0 = -1", "a1 00 20");
    // protocol_param_update/invalid-zap-2/00079-3451817f7fff6d82: a bignum in a word field
    m.put("key 5 = #6.2(h'01')", "a1 05 c24101");
    // protocol_param_update/invalid-zap-1/00079-fb53c9134cf5e6ff: a word past Word16
    m.put("key 4 = 65536 (Word16)", "a1 04 1a00010000");
    m.put("key 2 = 2^32 (Word32)", "a1 02 1b0000000100000000");
    // protocol_param_update/invalid-zap-1/00042-3fe3d7a49cba572e: a ratio without tag 30
    m.put("key 9 = [1, 2] without tag 30", "a1 09 820102");
    m.put("key 33 = #6.31([1, 2])", "a1 1821 d81f820102");
    // protocol_param_update/invalid-zap-2/00032-7c8364ad241936d3: a zero denominator
    m.put("key 9 = #6.30([1, 0])", "a1 09 d81e820100");
    m.put("key 19 = [#6.30([2^64, 1]), 1/2]", "a1 13 82 d81e82c24901000000000000000001" + R12);
    // protocol_param_update/invalid-zap-1/00024-e58dfcc2135053e6: a ratio term that is not integer
    m.put("key 9 = #6.30([undefined, 1])", "a1 09 d81e82f701");
    // cost_models/invalid-zap-1/00001-ad2b9a2724d90180: a language past Word8
    m.put("key 18 = {256: []}", "a1 12 a1 190100 80");
    // cost_models/invalid-zap-1/00003-65f62dc9ca1ba98a: a language that is not a uint
    m.put("key 18 = {-1: []}", "a1 12 a1 20 80");
    m.put("key 10 = 3/2 (unit interval)", "a1 0a d81e820302");
    m.put("key 9 = -1/2", "a1 09 d81e822002");
    m.put("key 9 = #6.30([1, 2, 3])", "a1 09 d81e83010203");
    m.put("key 9 = #6.30([1])", "a1 09 d81e8101");
    m.put("key 9 = 1/2 with a bignum over an indefinite byte string", "a1 09 d81e82 c25f4101ff 02");
    m.put("key 9 = 1/2 with the bignum tag in a two-byte head", "a1 09 d81e82 d80241 01 02");
    m.put("key 12 (not a Conway parameter)", "a1 0c " + R12);
    m.put("key 14 (not updatable in Conway)", "a1 0e 820a00");
    m.put("key 34 (Dijkstra only)", "a1 1822 01");
    m.put("key 48 (Dijkstra only)", "a1 1830 01");
    m.put("key 2 twice", "a2 02 190100 02 190200");
    m.put("key 20 = [2^63, 1]", "a1 14 82 1b8000000000000000 01");
    m.put("key 20 = [#6.2(h'01'), 1] (ex-unit terms are Word64)", "a1 14 82 c24101 01");
    m.put("key 20 is not an array", "a1 14 01");
    m.put("key 19 is not an array", "a1 13 01");
    m.put("key 25 with 4 thresholds", "a1 1819 84" + R12 + R12 + R12 + R12);
    m.put("key 25 is not an array", "a1 1819 01");
    m.put("key 18 = {0: [], 0: []} (a language twice)", "a1 12 a2 00 80 00 80");
    m.put("key 18 = {0: [2^63]} (past Int64)", "a1 12 a1 00 81 1b8000000000000000");
    m.put("key 18 = {0: [\"a\"]}", "a1 12 a1 00 81 6161");
    m.put("key 18 = {0: 1} (not a list)", "a1 12 a1 00 01");
    m.put("key 18 is not a map", "a1 12 80");
    m.put("a text key", "a1 6161 01");
    m.put("the update is the uint 0", "00");
    m.put("the update is an empty array", "80");
    return m;
  }

  /** Updates upstream accepts at decoder version 9 (Conway). */
  private static Map<String, String> plus9() {
    Map<String, String> m = new LinkedHashMap<>();
    m.put("empty update (refused later by a ledger rule, not by the decoder)", "a0");
    m.put("empty indefinite update", "bf ff");
    m.put("key 2 = 90112, key 10 = 3/1000", "a2 02 1a00016000 0a d81e82031903e8");
    m.put("key 4 = 65535, key 2 = 2^32 - 1", "a2 04 19ffff 02 1affffffff");
    m.put("key 0 = 2^64 - 1 (Word64)", "a1 00 1bffffffffffffffff");
    m.put("key 10 = 0/1 and key 11 = 1/1", "a2 0a d81e820001 0b d81e820101");
    m.put("key 9 as an indefinite list", "a1 09 d81e9f0102ff");
    m.put("key 9 = 1/2 with a bignum numerator", "a1 09 d81e82 c24101 02");
    m.put(
        "key 10 = 2^64 / 2^65 as bignums (reduces to 1/2)",
        "a1 0a d81e82 c249010000000000000000 c249020000000000000000");
    m.put("key 9 = -1/-2 (reduces to 1/2)", "a1 09 d81e822021");
    m.put("key 20 = [2^63 - 1, 0]", "a1 14 82 1b7fffffffffffffff 00");
    m.put("key 19 header-first RecD form", "a1 13 9fff" + R12 + R12);
    m.put("key 20 header-first RecD form", "a1 14 9fff 01 02");
    m.put("key 25 as an indefinite array", "a1 1819 9f" + R12 + R12 + R12 + R12 + R12 + "ff");
    m.put("key 26 with ten thresholds", "a1 181a 8a" + R12.repeat(10));
    m.put(
        "key 18 indefinite map and lists, negative, unknown language",
        "a1 12 bf 00 9f 20 01 ff 18c8 80 ff");
    m.put("key 18 = {0: [1]} (a short list for a known language)", "a1 12 a1 00 81 01");
    m.put("indefinite update map", "bf 02 190100 ff");
    return m;
  }

  /**
   * The shape of the cost-model update a parameter-change proposal carries on a real chain: key 18
   * only, the three Conway languages with their usual parameter counts (166, 175 and 297), values
   * of both signs. Built, not copied; the well-formed update must stay accepted at both versions.
   */
  @Test
  void aRealisticCostModelUpdateIsAccepted() {
    StringBuilder hex = new StringBuilder("a1 12 a3");
    int[] counts = {166, 175, 297};
    for (int language = 0; language < counts.length; language++) {
      hex.append(String.format(" %02x 99%04x", language, counts[language]));
      for (int i = 0; i < counts[language]; i++) {
        hex.append(i % 5 == 4 ? " 3a00001f40" : String.format(" 1a%08x", 100_000 + 17 * i));
      }
    }
    assertAll(Map.of("three languages", hex.toString()), CONWAY, false);
    assertAll(Map.of("three languages", hex.toString()), DIJKSTRA, false);
  }

  /** Updates upstream refuses at decoder version 12 (Dijkstra). */
  private static Map<String, String> minus12() {
    Map<String, String> m = new LinkedHashMap<>();
    m.put("key 9 = -1/2 (terms are Word64 from 12)", "a1 09 d81e822002");
    m.put("key 9 = 1/2 with a bignum numerator", "a1 09 d81e82 c24101 02");
    m.put("key 36 = 0 (NonZero)", "a1 1824 00");
    m.put("key 37 = 0/1 (positive interval)", "a1 1825 d81e820001");
    m.put("key 37 = 1 / (10^19 + 1)", "a1 1825 d81e82 01 1b8ac7230489e80001");
    m.put("key 38 = undefined", "a1 1826 f7");
    m.put("key 49", "a1 1831 01");
    m.put("key 12", "a1 0c " + R12);
    m.put("key 43 = 65536 (Word16)", "a1 182b 1a00010000");
    m.put("key 47 = [2^63, 1]", "a1 182f 82 1b8000000000000000 01");
    m.put("key 19 header-first RecD form (refused from 12)", "a1 13 9fff" + R12 + R12);
    m.put("key 2 twice", "a2 02 190100 02 190200");
    m.put("key 18 = {256: []}", "a1 12 a1 190100 80");
    m.put("key 18 = {0: [2^63]}", "a1 12 a1 00 81 1b8000000000000000");
    return m;
  }

  /** Updates upstream accepts at decoder version 12 (Dijkstra). */
  private static Map<String, String> plus12() {
    Map<String, String> m = new LinkedHashMap<>();
    m.put("key 36 = 1, key 34 = 2^32 - 1", "a2 1824 01 1822 1affffffff");
    m.put("key 37 = 1 / 10^19", "a1 1825 d81e82 01 1b8ac7230489e80000");
    m.put("key 38 = null", "a1 1826 f6");
    m.put("key 38 = 1/2", "a1 1826 " + R12);
    m.put(
        "keys 40-48",
        "a9 1828 01 1829 01 182a 01 182b 01 182c " + R12 + " 182d 01 182e 01 182f 820101 1830 01");
    m.put("key 19 as an ordinary indefinite array", "a1 13 9f" + R12 + R12 + "ff");
    m.put("key 20 as an ordinary indefinite array", "a1 14 9f 01 02 ff");
    m.put("key 9 as an indefinite list of Word64", "a1 09 d81e9f0102ff");
    m.put(
        "key 9 = 2^64 - 1 / 2^64 - 2 as Word64 terms",
        "a1 09 d81e82 1bffffffffffffffff 1bfffffffffffffffe");
    return m;
  }

  @Test
  void conwayRefusesEveryMalformedUpdate() {
    assertAll(minus9(), CONWAY, true);
  }

  @Test
  void conwayAcceptsEveryWellFormedUpdate() {
    assertAll(plus9(), CONWAY, false);
  }

  @Test
  void dijkstraRefusesEveryMalformedUpdate() {
    assertAll(minus12(), DIJKSTRA, true);
  }

  @Test
  void dijkstraAcceptsEveryWellFormedUpdate() {
    assertAll(plus12(), DIJKSTRA, false);
  }

  /** The Dijkstra keys and the unbounded ratio terms are a version gate, not a different walk. */
  @Test
  void theVersionGateSplitsTheKeySetAndTheRatioTerms() {
    assertAll(Map.of("key 40 at 9", "a1 1828 01"), CONWAY, true);
    assertAll(Map.of("key 40 at 12", "a1 1828 01"), DIJKSTRA, false);
    assertAll(Map.of("a bignum term at 9", "a1 09 d81e82 c24101 02"), CONWAY, false);
    assertAll(Map.of("a bignum term at 12", "a1 09 d81e82 c24101 02"), DIJKSTRA, true);
  }

  /** The framing of {@code Prices} and {@code ExUnits} (RecD below 12) is still the record's. */
  @Test
  void aWrongSizedRecordIsRefusedAtEveryVersion() {
    for (int v : new int[] {CONWAY, DIJKSTRA}) {
      assertAll(Map.of("key 20 with 3 fields", "a1 14 83 01 02 03"), v, true);
      assertAll(Map.of("key 19 with 1 field", "a1 13 81" + R12), v, true);
    }
  }

  /** A Dijkstra sub-transaction body (body key 23 of a top-level body) types its updates too. */
  @Test
  void aSubTransactionBodyTypesItsUpdateToo() {
    byte[] proposals =
        cat(
            hex("a1 14 81 84 00"),
            cat(hex("581d e0"), new byte[28]),
            cat(hex("84 00 f6"), hex("a1 04 1a00010000"), hex("f6")),
            cat(hex("82 60 5820"), new byte[32]));
    byte[] top = cat(hex("a1 17 81 83"), proposals, hex("a0 f6"));
    assertThrows(CborException.class, () -> TxPartGrammar.check(top, Part.BODY, DIJKSTRA));
    byte[] okProposals =
        cat(
            hex("a1 14 81 84 00"),
            cat(hex("581d e0"), new byte[28]),
            cat(hex("84 00 f6"), hex("a1 04 19ffff"), hex("f6")),
            cat(hex("82 60 5820"), new byte[32]));
    assertDoesNotThrow(
        () ->
            TxPartGrammar.check(
                cat(hex("a1 17 81 83"), okProposals, hex("a0 f6")), Part.BODY, DIJKSTRA));
  }

  /** {@link TxPartGrammar#normalize} never refuses, whatever the update holds. */
  @Test
  void normalizeNeverRefusesAMalformedUpdate() {
    for (String update : minus9().values()) {
      assertDoesNotThrow(() -> TxPartGrammar.normalize(body(hex(update)), Part.BODY), update);
    }
    for (String update : minus12().values()) {
      assertDoesNotThrow(() -> TxPartGrammar.normalize(body(hex(update)), Part.BODY), update);
    }
  }

  /**
   * The pre-Conway {@code update} (body key 6) has other key sets (12 to 15 are Alonzo keys) and is
   * not typed by this rule: the walk of a Babbage body is unchanged.
   */
  @Test
  void aPreConwayUpdateKeepsItsOwnKeysUntyped() {
    byte[] preConway =
        cat(hex("a4 0080 0180 0200 06 82 a1 581c"), new byte[28], hex("a2 0c 01 0e 820a00 00"));
    assertDoesNotThrow(() -> TxPartGrammar.check(preConway, Part.BODY, CONWAY));
  }

  /** A malformed update inside a refused body is a refusal of the transaction part. */
  @Test
  void theRefusalIsAGrammarRefusal() {
    assertThrows(
        TxPartGrammar.Refused.class,
        () -> TxPartGrammar.check(body(hex("a1 04 1a00010000")), Part.BODY, CONWAY));
  }
}
