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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.WitnessSet.PlutusScript.Language;
import com.zw3rk.bean.plutus.uplc.CekMachine;
import com.zw3rk.bean.plutus.uplc.CostModel;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.ExBudget;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import org.junit.jupiter.api.Test;

/**
 * Review follow-up (hc/plutus, 2026-11-15): with no protocol parameters, or none carrying cost
 * models, {@code Phase2Validator.costModelFor} evaluated every language under the static variant-E
 * model — for PlutusV1/V2 (and pre-van-Rossem V3) the wrong builtin semantics. It now uses the
 * language's own variant for the protocol version. Also the V3 diagnostic bridge selects its
 * variant by protocol version instead of always E.
 *
 * <p>(-) fail before (every case reported VARIANT_E); (+) unchanged cases.
 */
final class Regression_review_default_cost_model_variant {

  private static final ExBudget HUGE = new ExBudget(10_000_000_000L, 14_000_000L);

  private static CostModelTemplate variant(Language l, int pv) {
    return Phase2Validator.costModelFor(l, null, HUGE, pv, CostModel.TextMeasureMode.ENFORCE)
        .semanticsVariant();
  }

  /** (-) V1/V2 and pre-van-Rossem V3 get their own variant. */
  @Test
  void eachLanguageGetsItsOwnVariant() {
    assertEquals(CostModelTemplate.VARIANT_A, variant(Language.V1, 8));
    assertEquals(CostModelTemplate.VARIANT_B, variant(Language.V2, 10));
    assertEquals(CostModelTemplate.VARIANT_D, variant(Language.V1, 11));
    assertEquals(CostModelTemplate.VARIANT_C, variant(Language.V3, 10));
  }

  /** (-) So a V1 consByteString wraps modulo 256 as the chain does. */
  @Test
  void aV1ConsByteStringWrapsWithoutProtocolParameters() {
    CostModel cost =
        Phase2Validator.costModelFor(Language.V1, null, HUGE, 8, CostModel.TextMeasureMode.ENFORCE);
    CekMachine.evaluateWithinBudget(
        UplcParser.parse(
                "(program 1.0.0 [(builtin consByteString) (con integer 256) (con bytestring #)])")
            .term(),
        cost);
  }

  /** (+) V3 at van Rossem keeps the variant-E model. */
  @Test
  void v3AtVanRossemIsUnchanged() {
    assertEquals(CostModelTemplate.VARIANT_E, variant(Language.V3, 11));
  }

  /** (-) The V3 diagnostic bridge costs pre-van-Rossem division under variant C. */
  @Test
  void theV3BridgeSelectsItsVariantByProtocolVersion() {
    byte[] flat =
        UplcFlatEncoder.encode(
            UplcParser.parse(
                "(program 1.1.0 (lam ctx [(builtin divideInteger) (con integer 1) (con integer"
                    + " 1000000000000000000000000000000000000)]))"));
    long[] v3 = CostModelFromFlat.flatten(PlutusLanguage.PLUTUS_V3, CostModelTemplate.VARIANT_E);
    byte[] unitData = {(byte) 0xd8, 0x79, (byte) 0x80};
    String pre = ScriptDataBuilderBridge.evalV3OneArgDeployed(flat, unitData, v3, 10);
    String post = ScriptDataBuilderBridge.evalV3OneArgDeployed(flat, unitData, v3, 11);
    String preBudget = pre.lines().filter(l -> l.startsWith("budget")).findFirst().orElseThrow();
    String postBudget = post.lines().filter(l -> l.startsWith("budget")).findFirst().orElseThrow();
    assertTrue(!preBudget.equals(postBudget), pre + " vs " + post);
  }

  /**
   * The production shape that reaches the fallback: a shelley-genesis-only net ({@code
   * ShelleyGenesis.toParams} carries {@code CostModels.EMPTY}) and a pre-Conway snapshot (field
   * count <= 30) hold ProtocolParams with an empty cost-model map, not a null reference. The
   * fallback is the language's own variant for the protocol version, identical to the null case.
   */
  @Test
  void emptyCostModelsReachTheSameFallbackAsNull() {
    ProtocolParams empty = new ProtocolParams(44, 155_381);
    assertTrue(empty.costModels().isEmpty());
    for (Language l : new Language[] {Language.V1, Language.V2, Language.V3}) {
      for (int pv : new int[] {7, 8, 9, 10, 11}) {
        assertEquals(
            variant(l, pv),
            Phase2Validator.costModelFor(l, empty, HUGE, pv, CostModel.TextMeasureMode.ENFORCE)
                .semanticsVariant(),
            l + " PV" + pv);
      }
    }
  }

  /**
   * Once ANY cost model is deployed the fallback is closed: a language without one is a NoCostModel
   * failure (upstream's {@code NoCostModel}), never silently judged on defaults.
   */
  @Test
  void aDeployedMapMissingTheLanguageIsNotJudgedOnDefaults() {
    long[] v3 = CostModelFromFlat.flatten(PlutusLanguage.PLUTUS_V3, CostModelTemplate.VARIANT_E);
    ProtocolParams onlyV3 =
        new ProtocolParams(
            0,
            0,
            0,
            0,
            0,
            0,
            Ratio.ZERO,
            0,
            0,
            0,
            0,
            0,
            0,
            new CostModels(java.util.Map.of(CostModels.PLUTUS_V3, v3)));
    IllegalStateException e =
        org.junit.jupiter.api.Assertions.assertThrows(
            IllegalStateException.class,
            () ->
                Phase2Validator.costModelFor(
                    Language.V1, onlyV3, HUGE, 10, CostModel.TextMeasureMode.ENFORCE));
    assertTrue(e.getMessage().startsWith("NoCostModel"), e.getMessage());
    // The language that IS deployed uses the vector, with its own variant (V3 PV10 -> C).
    assertEquals(
        CostModelTemplate.VARIANT_C,
        Phase2Validator.costModelFor(
                Language.V3, onlyV3, HUGE, 10, CostModel.TextMeasureMode.ENFORCE)
            .semanticsVariant());
  }
}
