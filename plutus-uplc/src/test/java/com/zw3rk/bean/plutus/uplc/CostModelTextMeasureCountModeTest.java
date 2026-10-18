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
package com.zw3rk.bean.plutus.uplc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import org.junit.jupiter.api.Test;

/**
 * NDC-1: {@link CostModel.TextMeasureMode#COUNT} charges the legacy bytes measure and reports
 * whether the variant's character measure would have exhausted the declared budget.
 */
final class CostModelTextMeasureCountModeTest {

  private static final String APPEND_40 =
      "(program 1.0.0 [ [ (builtin appendString) (con string \""
          + "a".repeat(40)
          + "\") ]"
          + " (con string \""
          + "a".repeat(40)
          + "\") ])";

  // legacy (bytes quot 4: 10 + 10) = 1,280,240 / 624; variant C (40 + 40) = 4,877,660 / 684.
  private static final ExBudget LEGACY = new ExBudget(1_280_240, 624);
  private static final ExBudget VARIANT = new ExBudget(4_877_660, 684);

  private static CostModel model(
      CostModelTemplate t, PlutusLanguage l, ExBudget ceiling, CostModel.TextMeasureMode mode) {
    long[] vector = CostModelFromFlat.flatten(l, t);
    return new CostModel(CostModel.fromFlatList(l, vector, t), ceiling, t, mode);
  }

  private static CostModel c(ExBudget ceiling, CostModel.TextMeasureMode mode) {
    return model(CostModelTemplate.VARIANT_C, PlutusLanguage.PLUTUS_V3, ceiling, mode);
  }

  private static CekMachine.EvalResult run(String program, CostModel cost) {
    return CekMachine.evaluateWithinBudget(UplcParser.parse(program).term(), cost);
  }

  /** (+) legacy <= ceiling < variant: the verdict is unchanged and the disagreement is flagged. */
  @Test
  void flagsAScriptTheCharacterMeasureWouldFail() {
    // memory between the two: 650 holds the legacy 624 but not the variant 684.
    CostModel cost = c(new ExBudget(10_000_000, 650), CostModel.TextMeasureMode.COUNT);
    ExBudget spent = run(APPEND_40, cost).budget();
    assertEquals(LEGACY, spent, "COUNT charges the legacy bytes measure");
    assertEquals(VARIANT.cpu() - LEGACY.cpu(), cost.shadowTotal().cpu());
    assertEquals(VARIANT.memory() - LEGACY.memory(), cost.shadowTotal().memory());
    assertTrue(cost.textMeasureWouldChangeVerdict());
  }

  /** (-) a ceiling that holds even the variant measure is no disagreement. */
  @Test
  void noDisagreementWhenBothFit() {
    CostModel cost = c(new ExBudget(10_000_000, 700), CostModel.TextMeasureMode.COUNT);
    run(APPEND_40, cost);
    assertFalse(cost.textMeasureWouldChangeVerdict());
    assertEquals(VARIANT.memory() - LEGACY.memory(), cost.shadowTotal().memory(), "still shadowed");
  }

  /** (+) the cpu dimension alone is enough. */
  @Test
  void cpuAloneFlags() {
    CostModel cost = c(new ExBudget(2_000_000, 10_000), CostModel.TextMeasureMode.COUNT);
    run(APPEND_40, cost);
    assertTrue(cost.textMeasureWouldChangeVerdict());
  }

  /** (-) ENFORCE charges the variant measure: the same ceiling now fails the script itself. */
  @Test
  void enforceChargesTheVariantMeasure() {
    CostModel tight = c(new ExBudget(10_000_000, 650), CostModel.TextMeasureMode.ENFORCE);
    assertThrows(CostModel.BudgetExhausted.class, () -> run(APPEND_40, tight));
    CostModel ample = c(new ExBudget(10_000_000, 700), CostModel.TextMeasureMode.ENFORCE);
    assertEquals(VARIANT, run(APPEND_40, ample).budget());
    assertEquals(ExBudget.ZERO, ample.shadowTotal());
    assertFalse(ample.textMeasureWouldChangeVerdict());
  }

  /** (-) variants D-G: nothing to count, the same ceiling is just the bytes measure. */
  @Test
  void noShadowFromVariantD() {
    CostModel cost =
        model(
            CostModelTemplate.VARIANT_E,
            PlutusLanguage.PLUTUS_V3,
            new ExBudget(10_000_000, 650),
            CostModel.TextMeasureMode.COUNT);
    assertEquals(LEGACY, run(APPEND_40, cost).budget());
    assertEquals(ExBudget.ZERO, cost.shadowTotal());
    assertFalse(cost.textMeasureWouldChangeVerdict());
  }

  /** (-) a non-string builtin leaves the shadow at zero. */
  @Test
  void nonStringBuiltinHasNoShadow() {
    CostModel cost = c(new ExBudget(10_000_000, 650), CostModel.TextMeasureMode.COUNT);
    run("(program 1.0.0 [ [ (builtin addInteger) (con integer 1) ] (con integer 2) ])", cost);
    assertEquals(ExBudget.ZERO, cost.shadowTotal());
    assertFalse(cost.textMeasureWouldChangeVerdict());
  }

  /** (-) a model with no ceiling (counting mode) has no verdict to change. */
  @Test
  void noCeilingNoVerdict() {
    CostModel cost = c(null, CostModel.TextMeasureMode.COUNT);
    CekMachine.evaluateWithBudget(UplcParser.parse(APPEND_40).term(), cost);
    assertFalse(cost.textMeasureWouldChangeVerdict());
  }

  /**
   * (+) The shadow is signed. equalsString on strings whose bytes-measure sizes are equal (the
   * diagonal) but whose character sizes differ costs LESS under the character measure.
   */
  @Test
  void theShadowCanBeNegativeForEqualsString() {
    String program =
        "(program 1.0.0 [ [ (builtin equalsString) (con string \"aaaa\") ]"
            + " (con string \"éé\") ])";
    // chars 4 vs 2 (off the diagonal); bytes quot 4: 1 vs 1 (on the diagonal, dearer)
    CostModel cost = c(new ExBudget(10_000_000, 10_000), CostModel.TextMeasureMode.COUNT);
    run(program, cost);
    assertTrue(cost.shadowTotal().cpu() < 0, "cpu shadow " + cost.shadowTotal());
    assertFalse(cost.textMeasureWouldChangeVerdict());
  }

  /** reset() clears the shadow with the budget. */
  @Test
  void resetClearsTheShadow() {
    CostModel cost = c(new ExBudget(10_000_000, 650), CostModel.TextMeasureMode.COUNT);
    run(APPEND_40, cost);
    cost.reset();
    assertEquals(ExBudget.ZERO, cost.shadowTotal());
    assertEquals(ExBudget.ZERO, cost.total());
  }
}
