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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.UpdateProposals.ParamValue;
import com.zw3rk.bean.ledger.conway.UpdateProposals.ParamsUpdate;
import java.util.HexFormat;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Regression (defect <b>H1</b>): the {@code cost_models} (key 18), {@code ex_unit_prices} (key 19)
 * and {@code ex_units} (keys 20 and 21) of a pre-Conway update were skipped as one CBOR item of any
 * shape and kept. A boolean, or a list of another length, decoded as a parameter update.
 *
 * <p>The Haskell rule, cardano-ledger {@code a8202cd7f3}: keys 18 to 21 are {@code ppCostModels},
 * {@code ppPrices}, {@code ppMaxTxExUnits} and {@code ppMaxBlockExUnits} ({@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/PParams.hs:656-690}), each read with the {@code
 * decCBOR} of its type below decoder version 12 ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:295-297}). A body with an update is
 * read at the version of its era, 5 for Alonzo and 7 for Babbage ({@code
 * libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:116, :124}).
 *
 * <ul>
 *   <li>{@code CostModels} below version 9 is {@code decodeCostModelsFailing} ({@code
 *       libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:306-317, :466-467}): a map
 *       in either length form, a later pair of a language replacing an earlier one ({@code
 *       Map.fromList}, {@code
 *       libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:800-820}); the key
 *       a {@code Language} ({@code decodeEnumBounded}, {@code Plutus/Language.hs:332-334}, {@code
 *       Decoder.hs:701-709}); the value {@code decodeCostModelLegacy} ({@code
 *       CostModels.hs:319-337}): no language after {@code PlutusV2}, a list in either length form
 *       of {@code Int64} ({@code Decoder.hs:537-543, :1439-1440}) with exactly {@code
 *       costModelInitParamCount} entries, 166 for {@code PlutusV1} and 175 for {@code PlutusV2}
 *       ({@code CostModels.hs:233-241}), which Plutus must then accept ({@code mkCostModel}).
 *   <li>{@code Prices} is {@code RecD Prices <! From <! From} and {@code ExUnits} is {@code RecD
 *       ExUnits <! D decNat <! D decNat} below version 12 ({@code Plutus/ExUnits.hs:208-244}): a
 *       record of two whose header is read before its fields ({@code Decoding/Coders.hs:482,
 *       :499-502}), two {@code NonNegativeInterval}s, or two {@code Word64} that do not exceed
 *       {@code maxBound :: Int64}.
 * </ul>
 *
 * <p>The same at {@code cardano-ledger-conway-1.22.1.0}: {@code Alonzo/PParams.hs:666-695}, {@code
 * Core/PParams.hs:245-264}; {@code Plutus/CostModels.hs:304-315, :317-335, :231-239, :463-464};
 * {@code Decoding/Decoder.hs:775-795, :676-684, :512-518, :1313-1314}; {@code
 * Plutus/Language.hs:284-285}; {@code Plutus/ExUnits.hs:192-215}; {@code Decoding/Coders.hs:482,
 * :499-502}.
 *
 * <p>{@link UpdateProposals#fromTxBody} reads the body with its record headers normalized ({@code
 * TxPartGrammar.normalize}), where a {@code RecD} record of two is a definite list of two. That is
 * the form {@link UpdateProposals#decodeParamsUpdate} reads.
 */
final class Regression_h1_preconway_cost_models_and_ex_units {

  private static final HexFormat HEX = HexFormat.of();

  /** A definite list of {@code n} integers, each the one byte {@code 01}; {@code n} below 256. */
  private static String ints(int n) {
    return "98" + String.format("%02x", n) + "01".repeat(n);
  }

  /** A {@code PlutusV1} cost model: 166 integers. */
  private static final String V1 = ints(166);

  /** A {@code PlutusV2} cost model: 175 integers. */
  private static final String V2 = ints(175);

  /** {@code 30([577, 10000])} and {@code 30([721, 10000000])}. */
  private static final String PRICE_MEM = "d81e82190241192710";

  private static final String PRICE_STEPS = "d81e821902d11a00989680";

  private static ParamsUpdate decode(String updateHex) {
    return UpdateProposals.decodeParamsUpdate(HEX.parseHex(updateHex));
  }

  private static void assertRefused(String updateHex) {
    assertThrows(RuntimeException.class, () -> decode(updateHex), updateHex);
  }

  /** {@code {key: value}} decodes, and the value is kept verbatim. */
  private static void assertKept(int key, String valueHex) {
    String updateHex = "a1" + String.format("%02x", key) + valueHex;
    ParamsUpdate update = decode(updateHex);
    assertEquals(Set.of(key), update.fields().keySet(), updateHex);
    ParamValue value = update.value(key).orElseThrow();
    assertInstanceOf(ParamValue.Structured.class, value, updateHex);
    assertArrayEquals(HEX.parseHex(valueHex), value.raw(), updateHex);
  }

  // ---- fails before the fix: cost models -----------------------------------------------------

  /** {@code cost_models} is a map. */
  @Test
  void costModelsThatAreNotAMapAreRefused() {
    assertRefused("a112f5"); // {18: true}
    assertRefused("a11200"); // {18: 0}
    assertRefused("a11280"); // {18: []}
    assertRefused("a11240"); // {18: h''}
  }

  /** Below decoder version 9 a language is {@code PlutusV1} (0) or {@code PlutusV2} (1). */
  @Test
  void aLanguageTheLegacyDecoderDoesNotReadIsRefused() {
    assertRefused("a112a102" + ints(251)); // {18: {2: [251 integers]}}: PlutusV3
    assertRefused("a112a10480"); // {18: {4: []}}: no such language
    assertRefused("a112a120" + V1); // {18: {-1: […]}}
    assertRefused("a112a16130" + V1); // {18: {"0": […]}}
  }

  /** A cost model has exactly the count of its language: 166 or 175. */
  @Test
  void aCostModelOfAnotherLengthIsRefused() {
    assertRefused("a112a10083010203"); // {18: {0: [1, 2, 3]}}
    assertRefused("a112a100" + ints(165));
    assertRefused("a112a100" + ints(167));
    assertRefused("a112a100" + V2); // the count of PlutusV2 under PlutusV1
    assertRefused("a112a101" + ints(174));
    assertRefused("a112a101" + ints(176));
    assertRefused("a112a101" + V1);
    assertRefused("a112a1009f" + "01".repeat(165) + "ff"); // 165 in an indefinite list
  }

  /** A cost model is a list, and each entry an {@code Int64}. */
  @Test
  void aCostModelThatIsNotAListOfInt64IsRefused() {
    assertRefused("a112a10005"); // {18: {0: 5}}
    assertRefused("a112a10098a6" + "1bffffffffffffffff" + "01".repeat(165)); // 2^64 - 1
    assertRefused("a112a10098a6" + "3b8000000000000000" + "01".repeat(165)); // -2^63 - 1
    assertRefused("a112a10098a6" + "c24101" + "01".repeat(165)); // a bignum
    assertRefused("a112a10098a6" + "6131" + "01".repeat(165)); // a text
  }

  /** Every pair of the map is read, a pair that a later one replaces too. */
  @Test
  void everyCostModelOfTheMapIsRead() {
    assertRefused("a112a200" + V1 + "0183010203"); // {18: {0: valid, 1: [1, 2, 3]}}
    assertRefused("a112a20083010203" + "00" + V1); // {18: {0: [1, 2, 3], 0: valid}}
  }

  // ---- fails before the fix: prices and ex-units ---------------------------------------------

  /** {@code ex_unit_prices} is a record of two ratios. */
  @Test
  void pricesThatAreNotARecordOfTwoRatiosAreRefused() {
    assertRefused("a113f5"); // {19: true}
    assertRefused("a11300"); // {19: 0}
    assertRefused("a11381" + PRICE_MEM); // one field
    assertRefused("a11383" + PRICE_MEM + PRICE_STEPS + PRICE_STEPS); // three fields
    assertRefused("a113820102"); // {19: [1, 2]}: the fields are not ratios
    assertRefused("a11382" + PRICE_MEM + "f5");
  }

  /** {@code ex_units} is a record of two {@code Word64}, each at most {@code maxBound Int64}. */
  @Test
  void exUnitsThatAreNotARecordOfTwoWordsAreRefused() {
    for (String key : new String[] {"14", "15"}) { // max_tx_ex_units, max_block_ex_units
      assertRefused("a1" + key + "f5"); // true
      assertRefused("a1" + key + "00"); // 0
      assertRefused("a1" + key + "8101"); // [1]
      assertRefused("a1" + key + "83010203"); // [1, 2, 3]
      assertRefused("a1" + key + "82f501"); // [true, 1]
      assertRefused("a1" + key + "822001"); // [-1, 1]
      assertRefused("a1" + key + "82011b8000000000000000"); // [1, 2^63]
      assertRefused("a1" + key + "82c2410101"); // [a bignum, 1]
    }
  }

  /**
   * Below decoder version 12 the fields of a {@code RecD} record are not inside an indefinite list:
   * {@code [_ 1, 2]} is refused ("Excess terms in array").
   */
  @Test
  void aRecordWithItsFieldsInsideAnIndefiniteListIsRefused() {
    assertRefused("a1149f0102ff"); // {20: [_ 1, 2]}
    assertRefused("a1139f" + PRICE_MEM + PRICE_STEPS + "ff");
  }

  /**
   * The header-first form {@code 9f ff f1 f2} is the {@code RecD} record of two. A body is read
   * with it normalized (see {@link #theHeaderFirstRecordOfABodyIsReadNormalized}). Given as it is,
   * it is refused and not read as an empty list followed by other items.
   */
  @Test
  void aHeaderFirstRecordThatWasNotNormalizedIsRefused() {
    assertRefused("a1149fff0102");
    assertRefused("a2149fff0102" + "00182c"); // {20: 9f ff 1 2, 0: 44}
  }

  /** The update is refused as a whole: the transaction body carrying it does not decode. */
  @Test
  void theBodyCarryingAMalformedValueDoesNotDecode() {
    for (String update : new String[] {"a200182c12f5", "a200182c13f5", "a200182c14f5"}) {
      // {6: [{h'aa…' (28 bytes): {0: 44, 18 / 19 / 20: true}}, 5]}
      byte[] body = HEX.parseHex("a10682a1581c" + "aa".repeat(28) + update + "05");
      assertThrows(RuntimeException.class, () -> UpdateProposals.fromTxBody(body), update);
    }
  }

  // ---- the neighbours ------------------------------------------------------------------------

  /** Cost models the legacy decoder reads decode as before, and are kept verbatim. */
  @Test
  void validCostModelsStillDecode() {
    assertKept(18, "a0"); // no language
    assertKept(18, "a100" + V1);
    assertKept(18, "a101" + V2);
    assertKept(18, "a200" + V1 + "01" + V2);
    assertKept(18, "a201" + V2 + "00" + V1); // the order of the keys is not checked
    assertKept(18, "bf00" + V1 + "ff"); // a map of indefinite length
    assertKept(18, "a1009f" + "01".repeat(166) + "ff"); // a list of indefinite length
    assertKept(18, "a1180099" + "00a6" + "01".repeat(166)); // wider heads: 18 00, 99 00a6
    assertKept(18, "a200" + V1 + "00" + V1); // below version 9 the last pair of a language wins
    // negative and wide entries, and the two bounds of Int64
    assertKept(
        18,
        "a10098a6"
            + "20"
            + "1903e8"
            + "3903e8"
            + "1b7fffffffffffffff"
            + "3b7fffffffffffffff"
            + "01".repeat(161));
  }

  /** {@code [30([577, 10000]), 30([721, 10000000])]} decodes as before. */
  @Test
  void validPricesStillDecode() {
    assertKept(19, "82" + PRICE_MEM + PRICE_STEPS);
    assertKept(19, "9802" + PRICE_MEM + PRICE_STEPS); // the length of two in a one-byte argument
  }

  /** {@code [mem, steps]} decodes as before, for both keys, up to {@code maxBound Int64}. */
  @Test
  void validExUnitsStillDecode() {
    for (int key : new int[] {20, 21}) {
      assertKept(key, "821a009896801b00000002540be400"); // [10000000, 10000000000]
      assertKept(key, "820000");
      assertKept(key, "821b7fffffffffffffff1b7fffffffffffffff");
      assertKept(key, "98020102");
    }
  }

  /** The four keys beside each other and beside a scalar: every field is returned. */
  @Test
  void theFourValuesDecodeBesideEachOther() {
    ParamsUpdate update =
        decode(
            "a5"
                + "00182c"
                + ("12a100" + V1)
                + ("1382" + PRICE_MEM + PRICE_STEPS)
                + "14820102"
                + "15820304");
    assertEquals(Set.of(0, 18, 19, 20, 21), update.fields().keySet());
    assertEquals(44L, ((ParamValue.Uint) update.value(0).orElseThrow()).value());
    assertArrayEquals(HEX.parseHex("820304"), update.value(21).orElseThrow().raw());
  }

  /**
   * In a transaction body the header-first records are read as the definite records {@code
   * TxPartGrammar.normalize} makes of them: {@code 9f ff f1 f2} is kept as {@code 98 02 f1 f2}.
   */
  @Test
  void theHeaderFirstRecordOfABodyIsReadNormalized() {
    // {6: [{h'aa…' (28 bytes): {20: 9f ff 1 2, 19: 9f ff 30([577, 10000]) 30([721, 10000000])}},
    // 5]}
    byte[] body =
        HEX.parseHex(
            "a10682a1581c"
                + "aa".repeat(28)
                + ("a2" + "149fff0102" + "139fff" + PRICE_MEM + PRICE_STEPS)
                + "05");
    ParamsUpdate update =
        UpdateProposals.fromTxBody(body).orElseThrow().byGenesisKey().values().iterator().next();
    assertEquals(Set.of(19, 20), update.fields().keySet());
    assertArrayEquals(HEX.parseHex("98020102"), update.value(20).orElseThrow().raw());
    assertArrayEquals(
        HEX.parseHex("9802" + PRICE_MEM + PRICE_STEPS), update.value(19).orElseThrow().raw());
  }
}
