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

import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Phase2Validator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.plutus.uplc.CostModel;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder;
import com.zw3rk.bean.plutus.uplc.ExBudget;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.plutus.uplc.CekMachine;
import java.util.Arrays;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression: a deployed PlutusV1/V2 cost model must NOT make a script using a legacy
 * integer-division builtin spend {@code cpu=Long.MAX_VALUE} and false-"budget exhausted".
 *
 * <p>The A4 per-PV cost model uses variant-E (the PV11/V3 cost-function shape) as the
 * {@code fromFlatList} template. V3's 350 params are a bijection with variant-E, but V1/V2 carry
 * 10 extra legacy integer-division leaves ({@code divideInteger}/{@code modInteger}/{@code
 * quotientInteger}/{@code remainderInteger}) that have no V3 slot — {@code fromFlatList} pads them
 * with {@code maxBound}. A V1/V2 script using division then spends {@code cpu=Long.MAX_VALUE} → an
 * instant FALSE "budget exhausted" → a false phase-2 reject of a valid tx, and (via the collateral
 * path) a false phase-1 reject that HALTS an enforce follower. Observed live at Preview slot
 * 115548977 on real V2 SPEND txs (the contiguous-traffic HE-C5 run, A6).
 *
 * <p>Fix: {@code Phase2Validator.costModelFor} uses the deployed model ONLY for V3 (byte-exact);
 * V1/V2 fall back to variant-E (finite division cost — not byte-exact, but no maxBound).
 */
final class Regression_v2_costmodel_maxbound_false_exhaust {

  // (con integer 100) / (con integer 7) — a single legacy-division builtin application.
  private static final String DIV_PROGRAM =
      "(program 1.0.0 [ [ (builtin divideInteger) (con integer 100) ] (con integer 7) ])";

  // Generous ceiling: a real divideInteger costs far less; maxBound blows past it.
  private static final ExBudget CEILING = new ExBudget(10_000_000_000L, 10_000_000_000L);

  private static UplcAst.Term divTerm() {
    return UplcParser.parse(DIV_PROGRAM).term();
  }

  /** A ProtocolParams carrying a (synthetic but well-formed) deployed V2 cost vector. */
  private static ProtocolParams pparamsWithDeployedV2() {
    long[] v2 = new long[CostModelParamOrder.count(CostModelParamOrder.PlutusLanguage.PLUTUS_V2)];
    Arrays.fill(v2, 1000L); // plausible per-param cost; the bug is the UNMAPPED division leaves
    CostModels cm = new CostModels(Map.of(CostModels.PLUTUS_V2, v2));
    return new ProtocolParams(0, 0, 0, 0, 0, 0, com.zw3rk.bean.ledger.conway.Ratio.ZERO, 0, 0, 0, 0, 0, 0, cm);
  }

  @Test
  void rawV2FromFlatListFalseExhaustsOnDivision_documentsTheLimitation() {
    // The minus case: building the V2 model directly via fromFlatList pads the division leaves with
    // maxBound, so divideInteger blows the budget. This is exactly what costModelFor must NOT do.
    long[] v2 = new long[CostModelParamOrder.count(CostModelParamOrder.PlutusLanguage.PLUTUS_V2)];
    Arrays.fill(v2, 1000L);
    CostModel maxBoundModel =
        new CostModel(
            CostModel.fromFlatList(CostModelParamOrder.PlutusLanguage.PLUTUS_V2, v2), CEILING);
    assertThrows(
        CostModel.BudgetExhausted.class,
        () -> CekMachine.evaluateWithBudget(divTerm(), maxBoundModel),
        "the raw V2 fromFlatList model maxBound-pads division → false exhaustion");
  }

  @Test
  void costModelForV2FallsBackToVariantE_noFalseExhaust() {
    // The plus case (the fix): costModelFor(V2, deployed pparams) must return variant-E (finite
    // division cost), NOT the maxBound-padded V2 model — so a V2 division script evaluates fine.
    CostModel v2 =
        Phase2Validator.costModelFor(
            WitnessSet.PlutusScript.Language.V2, pparamsWithDeployedV2(), CEILING);
    CekMachine.EvalResult r =
        assertDoesNotThrow(
            () -> CekMachine.evaluateWithBudget(divTerm(), v2),
            "V2 division must cost a finite amount (variant-E fallback), not maxBound");
    assertTrue(
        r.budget().cpu() > 0 && r.budget().cpu() < 1_000_000_000L,
        "finite, reasonable division cost; was " + r.budget().cpu());
  }
}
