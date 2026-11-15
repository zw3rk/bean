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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.plutus.uplc.CekMachine;
import com.zw3rk.bean.plutus.uplc.CostModel;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.ExBudget;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression (G4): a PlutusV1/V2 script using a legacy integer-division builtin must be
 * <strong>byte-exact</strong> under the chain's <em>deployed</em> cost model — not the variant-E
 * fallback, which mis-budgets it.
 *
 * <p>The A4 cost model folded the on-chain V1/V2 cost vector onto the <em>variant-E</em> (PlutusV3)
 * shape, which <strong>removed</strong> the 10 legacy integer-division leaves
 * ({@code divideInteger}/{@code modInteger}/{@code quotientInteger}/{@code remainderInteger}). With
 * no slot for them, {@code fromFlatList} padded those leaves with {@code maxBound}, so a V1/V2
 * division script spent {@code cpu=Long.MAX_VALUE} → a false "budget exhausted" → a safe-direction
 * phase-2 divergence (bean too strict). The from-genesis preprod soak found ~16k such V2 txs
 * (ADR-0027); observed live at Preview slot 115548977.
 *
 * <p>G4 fix: {@code Phase2Validator.costModelFor} folds the deployed V1/V2 vector onto the
 * protocol-version-correct legacy-division template (variant A pre-Chang, B on Conway PV9/PV10,
 * D on PV11) — whose leaf names match the V1/V2 {@code ParamName} order exactly, so there is no
 * {@code maxBound} padding. This test pins the exact byte-exact {@link ExBudget} (cpu + memory) a
 * {@code divideInteger}/{@code modInteger} program costs under each deployed variant, and proves
 * the variant-E fallback would instead {@link CostModel.BudgetExhausted false-exhaust} on the same
 * vector — the bug this fix removes.
 *
 * <p>The deployed vectors are the real upstream variant A/B/D coefficients
 * ({@code IntersectMBO/plutus} @ {@code 252301c}; see {@code resources/cost-model/README.md}), so
 * the pinned budgets are grounded in the canonical cost model, not synthetic values.
 */
final class Regression_v1v2_costmodel_deployed_byte_exact {

  // (con integer 100) `div` (con integer 7) and `mod` — a single legacy-division builtin app.
  private static final String DIV =
      "(program 1.0.0 [ [ (builtin divideInteger) (con integer 100) ] (con integer 7) ])";
  private static final String MOD =
      "(program 1.0.0 [ [ (builtin modInteger) (con integer 100) ] (con integer 7) ])";

  // A ceiling far above any real division cost; the variant-E maxBound pad blows past it.
  private static final ExBudget CEILING = new ExBudget(10_000_000_000L, 10_000_000_000L);

  private static UplcAst.Term term(String prog) {
    return UplcParser.parse(prog).term();
  }

  /**
   * Evaluate {@code prog} for {@code language} under the deployed cost model whose flat vector is
   * the real upstream {@code template} coefficients — the production fold path
   * ({@link CostModel#fromFlatList(PlutusLanguage, long[], CostModelTemplate)}).
   */
  private static ExBudget deployedBudget(
      PlutusLanguage language, CostModelTemplate template, String prog) {
    long[] deployed = CostModelFromFlat.flatten(language, template);
    CostModel cost =
        new CostModel(CostModel.fromFlatList(language, deployed, template), CEILING, template);
    return CekMachine.evaluateWithBudget(term(prog), cost).budget();
  }

  @Test
  void v2DivideByteExactUnderEachDeployedVariant() {
    // The pinned byte-exact budgets per protocol version (variant). They DIFFER across A vs B/D
    // (variant A's division constant 196500 vs 85848), which is exactly why the variant must be
    // selected by the protocol version — a single static V1/V2 template would not be byte-exact.
    assertEquals(
        new ExBudget(568560, 601),
        deployedBudget(PlutusLanguage.PLUTUS_V2, CostModelTemplate.VARIANT_A, DIV),
        "V2 divideInteger under variant A (pre-Chang)");
    assertEquals(
        new ExBudget(308687, 601),
        deployedBudget(PlutusLanguage.PLUTUS_V2, CostModelTemplate.VARIANT_B, DIV),
        "V2 divideInteger under variant B (Conway PV9/PV10)");
    assertEquals(
        new ExBudget(308687, 601),
        deployedBudget(PlutusLanguage.PLUTUS_V2, CostModelTemplate.VARIANT_D, DIV),
        "V2 divideInteger under variant D (Conway PV11)");
  }

  @Test
  void v2ModByteExactUnderVariantBAndD() {
    // modInteger memory shape differs B (subtracted_sizes) vs D (linear_in_y2) — both still yield
    // the same byte-exact budget here; pin it so a future shape regression is caught.
    assertEquals(
        new ExBudget(308687, 601),
        deployedBudget(PlutusLanguage.PLUTUS_V2, CostModelTemplate.VARIANT_B, MOD),
        "V2 modInteger under variant B");
    assertEquals(
        new ExBudget(308687, 601),
        deployedBudget(PlutusLanguage.PLUTUS_V2, CostModelTemplate.VARIANT_D, MOD),
        "V2 modInteger under variant D");
  }

  @Test
  void v1DivideByteExactUnderDeployedVariant() {
    assertEquals(
        new ExBudget(568560, 601),
        deployedBudget(PlutusLanguage.PLUTUS_V1, CostModelTemplate.VARIANT_A, DIV),
        "V1 divideInteger under variant A (Alonzo)");
    assertEquals(
        new ExBudget(308687, 601),
        deployedBudget(PlutusLanguage.PLUTUS_V1, CostModelTemplate.VARIANT_D, DIV),
        "V1 divideInteger under variant D (Conway PV11)");
  }

  @Test
  void variantEFallbackFalseExhaustsOnTheSameVector() {
    // The minus case (the pre-G4 bug): folding the SAME deployed V2 vector onto the variant-E
    // template leaves the division cpu leaves at maxBound, so
    // the script false-exhausts — never the byte-exact 308687 the deployed model gives.
    long[] deployed = CostModelFromFlat.flatten(PlutusLanguage.PLUTUS_V2, CostModelTemplate.VARIANT_D);
    CostModel variantE =
        new CostModel(
            CostModel.fromFlatList(PlutusLanguage.PLUTUS_V2, deployed, CostModelTemplate.VARIANT_E),
            CEILING,
            CostModelTemplate.VARIANT_E);
    assertThrows(
        CostModel.BudgetExhausted.class,
        () -> CekMachine.evaluateWithBudget(term(DIV), variantE),
        "variant-E fallback maxBound-pads the division cpu leaves → false budget exhausted");
  }

  @Test
  void costModelForSelectsTheProtocolVersionVariant() {
    // The production entry point: Phase2Validator.costModelFor must select the variant by protocol
    // major (A pre-9, B 9..10, D >=11) and fold the deployed vector onto it byte-exactly — never
    // the variant-E fallback. A chain deploys the coefficients for the variant active at its
    // protocol version, so each PV is exercised with its OWN matching coefficient vector.
    assertEquals(
        new ExBudget(568560, 601),
        costModelForBudget(CostModelTemplate.VARIANT_A, 8),
        "costModelFor(V2, PV8) must use variant A");
    assertEquals(
        new ExBudget(308687, 601),
        costModelForBudget(CostModelTemplate.VARIANT_B, 9),
        "costModelFor(V2, PV9) must use variant B");
    assertEquals(
        new ExBudget(308687, 601),
        costModelForBudget(CostModelTemplate.VARIANT_B, 10),
        "costModelFor(V2, PV10) must use variant B");
    assertEquals(
        new ExBudget(308687, 601),
        costModelForBudget(CostModelTemplate.VARIANT_D, 11),
        "costModelFor(V2, PV11) must use variant D");
  }

  /**
   * Drive the production {@link Phase2Validator#costModelFor} for a V2 {@code divideInteger} at
   * {@code protocolMajor}, with pparams carrying the {@code deployed} variant's coefficients (the
   * realistic on-chain vector for that protocol version).
   */
  private static ExBudget costModelForBudget(CostModelTemplate deployed, int protocolMajor) {
    long[] v2 = CostModelFromFlat.flatten(PlutusLanguage.PLUTUS_V2, deployed);
    CostModels cm = new CostModels(Map.of(CostModels.PLUTUS_V2, v2));
    ProtocolParams pp = new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 0, cm);
    CostModel cost =
        Phase2Validator.costModelFor(
            WitnessSet.PlutusScript.Language.V2, pp, CEILING, protocolMajor);
    return CekMachine.evaluateWithBudget(term(DIV), cost).budget();
  }
}
