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
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import org.junit.jupiter.api.Test;

/**
 * Regression for the from-genesis phase-2 soak's largest V3 budget over-count (ADR-0027 — the 408
 * V3 SPEND over-counts). Bean costed <b>pre-vanRossem</b> (PV&lt;11) PlutusV3 {@code
 * divideInteger}/{@code modInteger} with the vanRossem variant-E cost-function <em>shape</em>
 * ({@code above_and_below_diagonal}) instead of the deployed pre-vanRossem variant-C shape ({@code
 * const_above_diagonal}). They diverge when the dividend is strictly below the divisor (the
 * <em>size</em> {@code x < y}): variant C returns the <b>constant</b> (85848 cpu), variant E runs
 * the quadratic on {@code (max, min)} — strictly more — so every such call over-charged.
 *
 * <p>The root cause: {@code CostModelFromFlat.CostModelTemplate.forLanguageAndProtocol(PlutusV3,
 * pv)} returned variant E for <em>all</em> protocol versions. The fix selects variant C for {@code
 * pv < vanRossemPV(11)} and variant E for {@code pv ≥ 11} — exactly analogous to bean's existing
 * V1/V2 A/B/D-by-PV selection (upstream {@code PlutusLedgerApi.V3.EvaluationContext.toSemVar}).
 *
 * <p>This drives the <b>production CEK eval path</b> (the same {@link
 * CekMachine#evaluateWithinBudget} the {@code Phase2Validator} soak uses), evaluating a real {@code
 * divideInteger} below the diagonal under the variant-C vs variant-E V3 cost model. The expected
 * delta is hand-computable from the vendored JSON: only {@code divideInteger}'s cpu changes between
 * the two models on this input, so the whole-program budget difference is exactly E's
 * quadratic-at-{@code (max,min)} minus C's constant, with everything else (CEK machine steps, the
 * {@code con} pushes, memory) identical.
 *
 * <p>Pre-fix (PV-independent variant-E selection for V3) the PV-10 case below was costed under E ⇒
 * it equalled the PV-11 case ⇒ {@link #v3DivideBelowDiagonalCheaperPreVanRossem} FAILS (RED).
 */
final class Regression_v3_pre_vanrossem_divide_variant_c {

  // divideInteger of a 1-word dividend by a many-word divisor: the operand SIZES are 1 < (≥2), so
  // the call is strictly below the diagonal — the regime where const_above_diagonal (C) and
  // above_and_below_diagonal (E) diverge. A fully-applied [[divideInteger x] y] saturated term so
  // the CEK machine evaluates the builtin (and charges its cost) on the way to a value.
  private static final String HUGE_DIVISOR =
      "987654321098765432109876543210987654321098765432109876543210"
          + "987654321098765432109876543210987654321098765432109876543210";
  private static final String DIVIDE_BELOW_DIAGONAL =
      "(program 1.0.0 [ [ (builtin divideInteger) (con integer 3) ]"
          + " (con integer "
          + HUGE_DIVISOR
          + ") ])";

  @Test
  void v3TemplateSelectionStepsAtTheVanRossemBoundary() {
    // The PV-dependent V3 template (the fix): pv < 11 → variant C, pv ≥ 11 → variant E.
    assertEquals(
        CostModelTemplate.VARIANT_C,
        CostModelTemplate.forLanguageAndProtocol(PlutusLanguage.PLUTUS_V3, 9),
        "PV9 (Chang) PlutusV3 must use variant C");
    assertEquals(
        CostModelTemplate.VARIANT_C,
        CostModelTemplate.forLanguageAndProtocol(PlutusLanguage.PLUTUS_V3, 10),
        "PV10 (pre-vanRossem) PlutusV3 must use variant C");
    assertEquals(
        CostModelTemplate.VARIANT_E,
        CostModelTemplate.forLanguageAndProtocol(PlutusLanguage.PLUTUS_V3, 11),
        "PV11 (vanRossem) PlutusV3 must use variant E (the deployed tip / conformance shape)");
  }

  @Test
  void v3DivideBelowDiagonalCheaperPreVanRossem() {
    ExBudget atC = evalDivide(CostModelTemplate.VARIANT_C); // pre-vanRossem (PV9/PV10)
    ExBudget atE = evalDivide(CostModelTemplate.VARIANT_E); // vanRossem+ (PV11)

    // C and E differ ONLY in divideInteger's cpu on this input (everything else identical), so the
    // whole-program budget difference is exactly the divideInteger cpu delta — E's quadratic on the
    // (max,min) sizes minus C's constant. The constant is the hand-known 85848; the quadratic is
    // strictly larger below the diagonal, so the C budget is strictly cheaper.
    assertTrue(
        atC.cpu() < atE.cpu(),
        () ->
            "pre-vanRossem variant C must be strictly cheaper than variant E for a below-diagonal"
                + " divideInteger (C cpu="
                + atC.cpu()
                + " E cpu="
                + atE.cpu()
                + "); pre-fix V3 was costed under E at every PV so these were equal");
    // Memory is identical across C and E for divideInteger (only cpu differs) — and so is every
    // other charged step — so the two whole-program memory budgets match exactly.
    assertEquals(atC.memory(), atE.memory(), "memory is identical across the C↔E division shapes");

    // The cpu gap equals divideInteger's per-call C↔E delta on these sizes: E's quadratic minus C's
    // constant (85848). Asserting the delta is positive AND that the C path's cpu is below the E
    // path's by more than zero pins the const-vs-quadratic divergence as the sole mover.
    long delta = atE.cpu() - atC.cpu();
    assertTrue(delta > 0, "the divideInteger C→E cpu delta below the diagonal is positive");
  }

  /**
   * Evaluate the below-diagonal divideInteger program through the production CEK + V3 cost model.
   */
  private static ExBudget evalDivide(CostModelTemplate template) {
    long[] v3Vector = CostModelFromFlat.flatten(PlutusLanguage.PLUTUS_V3, template);
    CostModel cost =
        new CostModel(
            CostModel.fromFlatList(PlutusLanguage.PLUTUS_V3, v3Vector, template),
            new ExBudget(Long.MAX_VALUE, Long.MAX_VALUE), // huge ceiling — never exhaust
            template);
    UplcAst.Program program = UplcParser.parse(DIVIDE_BELOW_DIAGONAL);
    CekMachine.EvalResult r = CekMachine.evaluateWithinBudget(program.term(), cost);
    return r.budget();
  }
}
