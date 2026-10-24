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
package com.zw3rk.bean.plutus.uplc.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.CekMachine;
import com.zw3rk.bean.plutus.uplc.CostModel;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.ExBudget;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import org.junit.jupiter.api.Test;

/**
 * NDC-1: a {@code (con string)} argument of {@code appendString}/{@code equalsString}/{@code
 * encodeUtf8} was sized by UTF-8 bytes {@code quot} 4 under every semantics variant; plutus sizes
 * it by <em>characters</em> under A, B and C and by bytes {@code quot} 4 only from D (plutus {@code
 * 48e9bf08f4} {@code Default/Builtins.hs:1502-1582}, {@code ExMemoryUsage.hs:325-340}).
 *
 * <p>The six expected totals are the amaru {@code conformance_extra} {@code
 * builtin_semantics_*_v3_*_pv10_regression} {@code .budget.expected} files (PlutusV3 at protocol
 * major 10: variant C). Hand check, ASCII {@code appendString} of two 40-character strings: sizes
 * 40 + 40 = 80, cpu {@code 80100 + 1000 + 59957 * 80 = 4,877,660}, mem {@code 600 + 4 + 80 = 684};
 * the same program under variant E (bytes: 10 + 10) is {@code 1,280,240 / 624}, the pre-fix figure
 * that this regression keeps for the variants that were right.
 */
final class Regression_ndc1_text_memory_per_semantics_variant {

  private static final String A40 = "a".repeat(40);
  private static final String E9 = "é".repeat(9);

  private static String append(String s) {
    return "(program 1.0.0 [ [ (builtin appendString) (con string \""
        + s
        + "\") ] (con string \""
        + s
        + "\") ])";
  }

  private static String equal(String s) {
    return "(program 1.0.0 [ [ (builtin equalsString) (con string \""
        + s
        + "\") ] (con string \""
        + s
        + "\") ])";
  }

  private static String encode(String s) {
    return "(program 1.0.0 [ (builtin encodeUtf8) (con string \"" + s + "\") ])";
  }

  /** Counting-mode total of {@code program} under {@code language}/{@code template}. */
  private static ExBudget total(
      PlutusLanguage language,
      CostModelTemplate template,
      CostModel.TextMeasureMode mode,
      String program) {
    long[] vector = CostModelFromFlat.flatten(language, template);
    CostModel cost =
        new CostModel(CostModel.fromFlatList(language, vector, template), null, template, mode);
    return CekMachine.evaluateWithBudget(UplcParser.parse(program).term(), cost).budget();
  }

  private static ExBudget v3(CostModelTemplate template, String program) {
    return total(PlutusLanguage.PLUTUS_V3, template, CostModel.TextMeasureMode.ENFORCE, program);
  }

  private static void assertBudget(long cpu, long mem, ExBudget actual, String what) {
    assertEquals(new ExBudget(cpu, mem), actual, what);
  }

  /** (+) The six amaru pv10 vectors, PlutusV3 under variant C. */
  @Test
  void theSixPv10VectorsMatchTheAmaruBudgets() {
    CostModelTemplate c = CostModelTemplate.VARIANT_C;
    assertBudget(4_877_660, 684, v3(c, append(A40)), "appendString ascii");
    assertBudget(1_160_326, 622, v3(c, append(E9)), "appendString multibyte");
    assertBudget(2_504_860, 601, v3(c, equal(A40)), "equalsString ascii");
    assertBudget(626_446, 601, v3(c, equal(E9)), "equalsString multibyte");
    assertBudget(1_765_940, 484, v3(c, encode(A40)), "encodeUtf8 ascii");
    assertBudget(435_389, 422, v3(c, encode(E9)), "encodeUtf8 multibyte");
  }

  /** (-) Variant E (protocol 11 and after) is untouched: bytes quot 4 as before. */
  @Test
  void variantEKeepsTheBytesMeasure() {
    CostModelTemplate e = CostModelTemplate.VARIANT_E;
    assertBudget(1_280_240, 624, v3(e, append(A40)), "appendString ascii, bytes");
    assertBudget(560_756, 612, v3(e, append(E9)), "appendString multibyte, bytes");
    // the pv11 control vector of amaru: 18 bytes quot 4 = 4
    assertBudget(220_784, 412, v3(e, encode(E9)), "encodeUtf8 multibyte pv11");
    // F and G cost as D and E: bytes
    assertEquals(
        v3(e, append(A40)).memory(), v3(CostModelTemplate.VARIANT_G, append(A40)).memory());
  }

  /** (+) A V1 script at protocol 8 (variant A) is charged the 80 characters, not 20. */
  @Test
  void variantAChargesCharactersToo() {
    String program = append(A40);
    ExBudget characters =
        total(
            PlutusLanguage.PLUTUS_V1,
            CostModelTemplate.VARIANT_A,
            CostModel.TextMeasureMode.ENFORCE,
            program);
    ExBudget bytes =
        total(
            PlutusLanguage.PLUTUS_V1,
            CostModelTemplate.VARIANT_A,
            CostModel.TextMeasureMode.COUNT,
            program);
    // appendString memory is added_sizes {4, 1}: 80 against 20 is exactly 60 more.
    assertEquals(60, characters.memory() - bytes.memory(), "mem: 80 chars against 20");
    assertTrue(characters.cpu() > bytes.cpu(), "cpu rises with the size");
    // and the bytes charge under A equals the variant-D charge (same coefficients are not claimed;
    // the legacy measure is the one this fix leaves behind under COUNT only)
  }

  /** (-) Under variants D-G the two modes are the same, whatever the string. */
  @Test
  void theModeIsIrrelevantFromVariantD() {
    for (CostModelTemplate t :
        new CostModelTemplate[] {
          CostModelTemplate.VARIANT_D, CostModelTemplate.VARIANT_E, CostModelTemplate.VARIANT_G
        }) {
      PlutusLanguage lang =
          t == CostModelTemplate.VARIANT_D ? PlutusLanguage.PLUTUS_V2 : PlutusLanguage.PLUTUS_V3;
      assertEquals(
          total(lang, t, CostModel.TextMeasureMode.ENFORCE, encode(E9)),
          total(lang, t, CostModel.TextMeasureMode.COUNT, encode(E9)),
          t.name());
    }
  }

  /** (+) A supplementary character is one character, not two UTF-16 units. */
  @Test
  void aSupplementaryCharacterIsOneCharacter() {
    // 3 x U+1F600: 3 characters, 12 bytes quot 4 = 3 -- the measures agree, and both are 3.
    String emoji = "😀".repeat(3);
    ExBudget c = v3(CostModelTemplate.VARIANT_C, encode(emoji));
    ExBudget e = v3(CostModelTemplate.VARIANT_E, encode(emoji));
    assertEquals(e.memory(), c.memory());
    assertEquals(c.cpu(), v3(CostModelTemplate.VARIANT_C, encode("abc")).cpu(), "3 characters");
  }
}
