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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.PParamUpdateGrammar;
import com.zw3rk.bean.cbor.TxPartGrammar;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * X12: a Plutus script sees each ratio of a proposed parameter change as the value the ledger read,
 * in lowest terms, however the proposal spelled it.
 *
 * <p>The rule (cardano-ledger {@code a8202cd7f3}). The Plutus V3 view of a {@code ParameterChange}
 * is {@code ChangedParameters (dataToBuiltinData (toPlutusData update))} ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:822-823}): a map of {@code toPlutusData} of
 * each field the update sets, under the field's update key ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:200-206}). A bounded ratio is {@code
 * toPlutusData . unboundRational} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ToPlutusData.hs:91-101}), and a {@code
 * Rational} is {@code List [I num, I denom]} of the two terms it holds ({@code :86-87}); the two
 * prices are a list of two of them ({@code :114-115}) and a voting-threshold group a list of five
 * or ten ({@code PParams.hs:377-385, :448-461}). {@code unboundRational} is {@code toInteger
 * (numerator r) % toInteger (denominator r)} of the stored {@code Ratio Word64} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:303-304, :346-347}).
 *
 * <p>That stored ratio is not the written pair. Below decoder version 12 the decoder is {@code
 * Plain.decodeRationalWithTag} then {@code boundRational} ({@code BaseTypes.hs:396-403, :419-428}):
 * {@code assertTag 30}, a list in either length form of exactly two {@code decodeInteger} terms, a
 * non-zero denominator, and the value {@code n % d} ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-168}); {@code boundRational}
 * keeps a value whose reduced terms are within {@code Word64} ({@code BaseTypes.hs:349-361}).
 * {@code %} divides both terms by their greatest common divisor and puts the sign on the numerator,
 * so {@code 30([-1, -2])}, the bignum pair {@code 30([2(h'01'), 2(h'02')])}, the indefinite list
 * {@code 30([_ 1, 2])} and {@code 30([2, 4])} are all {@code 1 % 2}, and each reaches a script as
 * {@code List [I 1, I 2]}.
 *
 * <p>{@code cardano-ledger-conway-1.22.1.0}, the relays' revision, has the same text: {@code
 * TxInfo.hs:781-782}, {@code PParams.hs:198-204, :375-383, :446-459}, {@code ToPlutusData.hs:73-88,
 * :101-102}, {@code BaseTypes.hs:287-288, :330-331, :333-345, :380-387}, {@code Plain.hs:159-168}.
 * The pin differs only from decoder version 12, where it reads each written term as a {@code
 * Word64} ({@code BaseTypes.hs:419-428}; {@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:263-272}); the
 * translation of what it read is the same.
 *
 * <p>The path. The transaction gate ({@link PParamUpdateGrammar}) admits each of these spellings,
 * the proposal keeps the bytes of its update, and {@code ScriptContextBuilder} hands them to {@link
 * ScriptDataBuilder#changedParameters} for the transaction info of every Plutus V3 script of that
 * transaction, the guardrail script included. Inputs are hand-built CBOR; the expected values are
 * hand-built Plutus {@code Data} (a list is an indefinite array, a map a definite one).
 */
final class Regression_x12_changed_parameters_ratio_is_the_reduced_value {

  /** {@code 30([1, 2])}, the canonical spelling. */
  private static final String HALF = "d81e 82 01 02";

  /** {@code List [I 1, I 2]}. */
  private static final String HALF_DATA = "9f 01 02 ff";

  /** Spellings of {@code 1 % 2} other than the canonical one, by name. */
  private static final Map<String, String> SPELLINGS_OF_HALF = spellingsOfHalf();

  private static Map<String, String> spellingsOfHalf() {
    Map<String, String> m = new LinkedHashMap<>();
    m.put("30([-1, -2])", "d81e 82 20 21");
    m.put("30([2(h'01'), 2(h'02')])", "d81e 82 c24101 c24102");
    m.put("30([3(h'00'), 3(h'01')])", "d81e 82 c34100 c34101"); // (-1) % (-2)
    m.put("30([_ 1, 2])", "d81e 9f 01 02 ff");
    m.put("30([2, 4])", "d81e 82 02 04");
    return m;
  }

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s.replace(" ", ""));
  }

  private static byte[] changedParameters(String update) {
    return ScriptDataBuilder.changedParameters(hex(update));
  }

  /** The transaction gate's verdict on {@code update} at the Conway decoder version. */
  private static void conwayGate(String update) {
    PParamUpdateGrammar.read(
        new CborReader(MemorySegment.ofArray(hex(update))),
        PParamUpdateGrammar.Rules.CONWAY,
        new PParamUpdateGrammar.Sink() {});
  }

  /** {@code count} copies of {@code item}. */
  private static String times(int count, String item) {
    return item.repeat(count);
  }

  // ---- (-) the spellings the old reader misread or could not read ----------------------------

  /**
   * A pair of negative terms. The old reader passed the written terms on, so a script saw {@code
   * List [I (-1), I (-2)]} where the ledger hands it {@code List [I 1, I 2]}.
   */
  @Test
  void aRatioOfTwoNegativeTermsReachesAScriptAsItsReducedValue() {
    String update = "a1 0a d81e 82 20 21"; // {10: 30([-1, -2])}
    assertDoesNotThrow(() -> conwayGate(update), "the gate admits the update");
    assertArrayEquals(hex("a1 0a" + HALF_DATA), changedParameters(update));
  }

  /**
   * A pair of bignums, positive or negative. The old reader took major types 0 and 1 only and
   * failed on the tag, so no script context could be built for the transaction.
   */
  @Test
  void aRatioOfBignumTermsReachesAScriptAsItsReducedValue() {
    String positive = "a1 0a d81e 82 c24101 c24102"; // {10: 30([2(h'01'), 2(h'02')])}
    String negative = "a1 0a d81e 82 c34100 c34101"; // {10: 30([3(h'00'), 3(h'01')])}
    assertDoesNotThrow(() -> conwayGate(positive), "the gate admits the update");
    assertDoesNotThrow(() -> conwayGate(negative), "the gate admits the update");
    assertArrayEquals(hex("a1 0a" + HALF_DATA), changedParameters(positive));
    assertArrayEquals(hex("a1 0a" + HALF_DATA), changedParameters(negative));
  }

  /**
   * A ratio in an indefinite list ends at its break. The old reader left the break unread: in a
   * definite map the next key was read from it and the read failed; in an indefinite map it closed
   * the map, and the fields after the ratio never reached the script.
   */
  @Test
  void aRatioInAnIndefiniteListEndsAtItsBreak() {
    // {10: 30([_ 1, 2]), 11: 30([1, 4])} in a definite and in an indefinite map
    String definiteMap = "a2 0a d81e 9f 01 02 ff 0b d81e 82 01 04";
    String indefiniteMap = "bf 0a d81e 9f 01 02 ff 0b d81e 82 01 04 ff";
    byte[] expected = hex("a2 0a" + HALF_DATA + "0b 9f 01 04 ff");
    assertDoesNotThrow(() -> conwayGate(definiteMap), "the gate admits the update");
    assertDoesNotThrow(() -> conwayGate(indefiniteMap), "the gate admits the update");
    assertArrayEquals(expected, changedParameters(definiteMap));
    assertArrayEquals(expected, changedParameters(indefiniteMap));
  }

  /**
   * A pair with a common factor, and a zero over any denominator. {@code %} reduces, so {@code
   * 30([2, 4])} is {@code 1 % 2} and {@code 30([0, 5])} is {@code 0 % 1}; the old reader showed a
   * script the written terms.
   */
  @Test
  void aRatioWithACommonFactorReachesAScriptInLowestTerms() {
    assertArrayEquals(hex("a1 0a" + HALF_DATA), changedParameters("a1 0a d81e 82 02 04"));
    assertArrayEquals(hex("a1 0a 9f 00 01 ff"), changedParameters("a1 0a d81e 82 00 05"));
    // 30([2^63, 2^64 - 2]): unsigned terms past a signed 64-bit integer, reduced all the same.
    assertArrayEquals(
        hex("a1 09 9f 1b4000000000000000 1b7fffffffffffffff ff"),
        changedParameters("a1 09 d81e 82 1b8000000000000000 1bfffffffffffffffe"));
  }

  /**
   * Every position that holds a ratio: the single-ratio fields of Conway (9, 10, 11, 33) and of
   * Dijkstra (37, 38, 39, 44), the two prices (19) and the two voting-threshold groups (25 of five,
   * 26 of ten). Each spelling of one half reaches a script as the canonical spelling does. The
   * Conway gate admits every spelling at a Conway key; the Dijkstra keys are read with the same
   * terms, a superset of the {@code Word64} terms the pin reads from decoder version 12.
   */
  @Test
  void everyRatioPositionReadsEachSpellingAsTheCanonicalOne() {
    for (Map.Entry<String, String> spelling : SPELLINGS_OF_HALF.entrySet()) {
      String half = spelling.getValue();
      String what = spelling.getKey() + " at key ";
      for (String key : new String[] {"09", "0a", "0b", "1821"}) {
        String update = "a1" + key + half;
        assertDoesNotThrow(() -> conwayGate(update), what + key);
        assertArrayEquals(hex("a1" + key + HALF_DATA), changedParameters(update), what + key);
      }
      for (String key : new String[] {"1825", "1826", "1827", "182c"}) {
        assertArrayEquals(
            hex("a1" + key + HALF_DATA), changedParameters("a1" + key + half), what + key);
      }
      String prices = "a1 13 82" + times(2, half);
      assertDoesNotThrow(() -> conwayGate(prices), what + "19");
      assertArrayEquals(
          hex("a1 13 9f" + times(2, HALF_DATA) + "ff"), changedParameters(prices), what + "19");
      String pool = "a1 1819 85" + times(5, half);
      assertDoesNotThrow(() -> conwayGate(pool), what + "25");
      assertArrayEquals(
          hex("a1 1819 9f" + times(5, HALF_DATA) + "ff"), changedParameters(pool), what + "25");
      String dRep = "a1 181a 8a" + times(10, half);
      assertDoesNotThrow(() -> conwayGate(dRep), what + "26");
      assertArrayEquals(
          hex("a1 181a 9f" + times(10, HALF_DATA) + "ff"), changedParameters(dRep), what + "26");
    }
  }

  // ---- (+) the valid neighbour: what the old reader already read right -----------------------

  /**
   * A canonical ratio in lowest terms is read as before, at every position, a term in {@code [2^63,
   * 2^64)} included, and the fields beside it stay in the order of the update.
   */
  @Test
  void aCanonicalRatioInLowestTermsIsUnchanged() {
    assertArrayEquals(hex("a1 0a" + HALF_DATA), changedParameters("a1 0a" + HALF));
    // {0: 44, 9: 30([3, 10]), 10: 30([3, 1000]), 11: 30([1, 5]), 29: 6}
    assertArrayEquals(
        hex("a5 00 182c 09 9f 03 0a ff 0a 9f 03 1903e8 ff 0b 9f 01 05 ff 181d 06"),
        changedParameters(
            "a5 00 182c 09 d81e 82 03 0a 0a d81e 82 03 1903e8 0b d81e 82 01 05 181d 06"));
    // {19: [30([577, 10000]), 30([721, 10000000])]}, the mainnet prices
    assertArrayEquals(
        hex("a1 13 9f 9f 190241 192710 ff 9f 1902d1 1a00989680 ff ff"),
        changedParameters("a1 13 82 d81e 82 190241 192710 d81e 82 1902d1 1a00989680"));
    // {9: 30([1, 2^64 - 1])}
    assertArrayEquals(
        hex("a1 09 9f 01 1bffffffffffffffff ff"),
        changedParameters("a1 09 d81e 82 01 1bffffffffffffffff"));
    for (String key : new String[] {"09", "0a", "0b", "1821", "1825", "1826", "1827", "182c"}) {
      assertArrayEquals(hex("a1" + key + HALF_DATA), changedParameters("a1" + key + HALF), key);
    }
    assertArrayEquals(
        hex("a1 1819 9f" + times(5, HALF_DATA) + "ff"),
        changedParameters("a1 1819 85" + times(5, HALF)));
    assertArrayEquals(
        hex("a1 181a 9f" + times(10, HALF_DATA) + "ff"),
        changedParameters("a1 181a 8a" + times(10, HALF)));
  }

  // ---- (-) what no ledger decodes stays out of a script context ------------------------------

  /**
   * A pair no bounded ratio decodes from is not translated: a zero denominator ({@code
   * Plain.hs:165}), a list of other than two terms ({@code :167}), a tag other than 30 ({@code
   * :161, :180-188}), a value below zero or a reduced term past {@code Word64} ({@code
   * BaseTypes.hs:349-361}). The gate refuses each first, so none reaches the reader from a
   * transaction; the old reader translated the first four.
   */
  @Test
  void aPairThatIsNoBoundedRatioIsRefused() {
    Map<String, String> refused = new LinkedHashMap<>();
    refused.put("a zero denominator", "a1 0a d81e 82 01 00");
    refused.put("three terms", "a1 0a d81e 83 01 02 03");
    refused.put("tag 31", "a1 0a d81f 82 01 02");
    refused.put("a value below zero", "a1 0a d81e 82 20 02");
    refused.put("one term", "a1 0a d81e 81 01");
    refused.put("a reduced term of 2^64", "a1 09 d81e 82 01 c249010000000000000000");
    for (Map.Entry<String, String> e : refused.entrySet()) {
      assertThrows(TxPartGrammar.Refused.class, () -> conwayGate(e.getValue()), e.getKey());
      assertThrows(RuntimeException.class, () -> changedParameters(e.getValue()), e.getKey());
    }
  }
}
