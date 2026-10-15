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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.CostModel;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.ExBudget;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The A4 model-selection gate: {@link Phase2Validator#costModelFor} must charge against the chain's
 * <em>deployed</em> per-protocol-version cost model when the active protocol parameters carry one,
 * and otherwise fall back to the static variant-E default — byte-identical to bean's pre-A4
 * behaviour.
 *
 * <p>The cost model → execution budget is consensus-critical, so this asserts both directions:
 *
 * <ul>
 *   <li><b>positive</b> — pparams carrying a V3 cost model produce a model that USES it: the
 *       variant-E flattened vector reproduces the default budget exactly (no divergence on the
 *       current protocol version), and a <em>perturbed</em> deployed vector produces a
 *       <em>different</em> budget (proving the deployed numbers are actually threaded through, not
 *       silently the static model);
 *   <li><b>negative</b> — EMPTY cost models fall back to the variant-E default (today's behaviour).
 * </ul>
 *
 * <p>The budget is exercised through {@link CostModel}'s public charge API (startup + a term step +
 * a saturated {@code addInteger}), which is exactly what the CEK machine charges per evaluation.
 */
final class Phase2CostModelSelectionTest {

  /** A representative spend a CEK evaluation incurs: startup + one term step + one builtin app. */
  private static ExBudget representativeSpend(CostModel cost) {
    cost.chargeStartup();
    cost.addTermCost(new UplcAst.Term.Variable(new UplcAst.Name("x", 1)));
    cost.addBuiltinCost(
        UplcAst.BuiltinFunction.ADD_INTEGER,
        List.of(
            new UplcAst.Const.IntegerValue(java.math.BigInteger.valueOf(7)),
            new UplcAst.Const.IntegerValue(java.math.BigInteger.valueOf(11))));
    return cost.total();
  }

  /** A generous ceiling so nothing aborts — we are measuring spend, not budget exhaustion. */
  private static final ExBudget HUGE = new ExBudget(Long.MAX_VALUE, Long.MAX_VALUE);

  private static ProtocolParams pparamsWith(CostModels costModels) {
    return new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 0, costModels);
  }

  @Test
  void deployedV3VariantEVectorReproducesTheDefaultBudgetExactly() {
    // The deployed vector IS variant-E (the PV11 PlutusV3 shape), so selecting it must charge
    // identically to the static default — conformance / current-PV byte-exactness.
    long[] v3 = CostModelFromFlat.flattenVariantE(PlutusLanguage.PLUTUS_V3);
    ProtocolParams pp = pparamsWith(new CostModels(Map.of(CostModels.PLUTUS_V3, v3)));

    CostModel deployed =
        Phase2Validator.costModelFor(WitnessSet.PlutusScript.Language.V3, pp, HUGE);
    CostModel fallback = new CostModel(HUGE); // the static variant-E default

    assertEquals(
        representativeSpend(fallback),
        representativeSpend(deployed),
        "deployed variant-E V3 model must charge identically to the static default");
  }

  @Test
  void deployedVectorIsActuallyThreadedThroughNotSilentlyTheStatic() {
    // Perturb the deployed vector (inflate every coefficient) → the selected model MUST charge a
    // different budget. If costModelFor silently returned the static model this would pass equal,
    // masking a consensus fault, so this is the load-bearing positive assertion.
    long[] perturbed = CostModelFromFlat.flattenVariantE(PlutusLanguage.PLUTUS_V3);
    for (int i = 0; i < perturbed.length; i++) {
      // Bump real coefficients; leave any maxBound (Long.MAX_VALUE) pads alone to avoid overflow.
      if (perturbed[i] != Long.MAX_VALUE) {
        perturbed[i] += 1000;
      }
    }
    ProtocolParams pp = pparamsWith(new CostModels(Map.of(CostModels.PLUTUS_V3, perturbed)));

    CostModel deployed =
        Phase2Validator.costModelFor(WitnessSet.PlutusScript.Language.V3, pp, HUGE);
    CostModel fallback = new CostModel(HUGE);

    assertNotEquals(
        representativeSpend(fallback),
        representativeSpend(deployed),
        "a perturbed deployed vector must change the charged budget — the deployed numbers must be"
            + " threaded through, not the static model");
  }

  @Test
  void emptyCostModelsFallBackToTheVariantEDefault() {
    // Negative: no deployed model (pre-Conway / never carried one) → variant-E default, the
    // behaviour bean had before A4.
    ProtocolParams pp = pparamsWith(CostModels.EMPTY);

    CostModel selected =
        Phase2Validator.costModelFor(WitnessSet.PlutusScript.Language.V3, pp, HUGE);
    CostModel fallback = new CostModel(HUGE);

    assertEquals(
        representativeSpend(fallback),
        representativeSpend(selected),
        "EMPTY cost models must fall back to the static variant-E default");
  }

  @Test
  void nullPparamsFallsBackToTheVariantEDefault() {
    // Negative edge: the public evaluateScripts overloads accept a null pparams (many unit tests
    // and the pre-A4 eval path pass null). costModelFor MUST fall back to variant-E rather than
    // NPE — a NPE would be caught by the eval loop and spuriously fail every script (it broke the
    // multi-mint / cert-reward phase-2 regression tests during A4 development).
    CostModel selected =
        Phase2Validator.costModelFor(WitnessSet.PlutusScript.Language.V3, null, HUGE);
    CostModel fallback = new CostModel(HUGE);

    assertEquals(
        representativeSpend(fallback),
        representativeSpend(selected),
        "a null pparams must fall back to the variant-E default, not throw");
  }

  @Test
  void aLanguageWithoutADeployedModelHasNoCostModelEvenIfOthersAreDeployed() {
    // Only V3 is deployed; a V1 script has no cost model (its language has no deployed vector),
    // independent of V3's presence — the lookup is per-language, not "any model present". Upstream
    // fails script collection with NoCostModel (cardano-ledger a8202cd7f3,
    // eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/Evaluate.hs:159; cardano-ledger-conway-
    // 1.22.1.0 :188), so no template stands in for it (X60).
    long[] v3 = CostModelFromFlat.flattenVariantE(PlutusLanguage.PLUTUS_V3);
    ProtocolParams pp = pparamsWith(new CostModels(Map.of(CostModels.PLUTUS_V3, v3)));

    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () -> Phase2Validator.costModelFor(WitnessSet.PlutusScript.Language.V1, pp, HUGE));
    assertTrue(e.getMessage().contains("NoCostModel"), e.getMessage());
  }
}
