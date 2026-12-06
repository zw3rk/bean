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
package com.zw3rk.bean.node.genesis;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.GenesisPParams;
import com.zw3rk.bean.ledger.conway.HardForkPParams;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Wave 1 audit batch C, genesis parameter inputs: CN27 (conway-genesis V3 array length), CN61 and
 * CN62 (the lenient {@code extraConfig.costModels} read), CN63 (Word64 ExUnits), CN45 (the reward
 * engine's 1/f).
 */
final class GenesisParamInputsAuditTest {

  // ------------------------------------------------------------------------------------- CN27

  /** The live conway genesis with its {@code plutusV3CostModel} cut to {@code n} values. */
  private static String conwayWithV3Length(int n) throws Exception {
    String json = LiveGenesisFiles.text("conway-genesis.json");
    int at = json.indexOf("\"plutusV3CostModel\"");
    int open = json.indexOf('[', at);
    int close = json.indexOf(']', open);
    StringBuilder v = new StringBuilder("[");
    for (int i = 0; i < n; i++) {
      v.append(i == 0 ? "" : ",").append(i + 1);
    }
    return json.substring(0, open) + v + "]" + json.substring(close + 1);
  }

  @Test
  void cn27_theConwayV3ArrayMustHaveExactly251Values() throws Exception {
    // (+) the live file (251) is accepted.
    GenesisPParams.ConwayExtras live =
        GenesisParamInputs.conwayExtras(LiveGenesisFiles.text("conway-genesis.json"));
    assertEquals(251, live.plutusV3CostModel().length);
    // (-) a 10-entry model used to seed the era cost model; so does one entry short or long.
    for (int n : new int[] {10, 250, 252}) {
      String json = conwayWithV3Length(n);
      IllegalArgumentException refused =
          assertThrows(
              IllegalArgumentException.class, () -> GenesisParamInputs.conwayExtras(json), "n=" + n);
      assertTrue(refused.getMessage().contains("251"), refused.getMessage());
    }
    // (regression) the 251 rebuilt by hand is accepted exactly as the file.
    assertEquals(251, GenesisParamInputs.conwayExtras(conwayWithV3Length(251)).plutusV3CostModel().length);
  }

  // --------------------------------------------------------------------------- CN61 / CN62

  private static String extra(String costModels) {
    return "{\"extraConfig\": {\"costModels\": " + costModels + "}}";
  }

  @Test
  void cn61_unknownExtraConfigLanguagesAreIgnoredNotRefused() {
    // (+) a known language still comes through.
    Map<Integer, long[]> known = GenesisParamInputs.extraCostModels(extra("{\"PlutusV2\": [1, 2, 3]}"), false);
    assertArrayEquals(new long[] {1, 2, 3}, known.get(CostModels.PLUTUS_V2));
    // (-) regression CN61: PlutusV5 and the lenient parser's "Unknown" bucket used to throw.
    Map<Integer, long[]> out =
        GenesisParamInputs.extraCostModels(
            extra("{\"PlutusV5\": [1, 2], \"Unknown\": {\"3\": [7, 8]}, \"PlutusV2\": [4]}"), false);
    assertEquals(1, out.size(), "only the known language is kept");
    assertArrayEquals(new long[] {4}, out.get(CostModels.PLUTUS_V2));
    assertTrue(GenesisParamInputs.extraCostModels(extra("{\"PlutusV5\": [1]}"), false).isEmpty());
  }

  /** A named PlutusV1 map of the first {@code names} parameter names (value i for name i). */
  private static String namedV1(int names) {
    List<String> order =
        CostModelParamOrder.names(CostModelParamOrder.PlutusLanguage.PLUTUS_V1);
    StringBuilder sb = new StringBuilder("{");
    for (int i = 0; i < names; i++) {
      sb.append(i == 0 ? "" : ", ").append('"').append(order.get(i)).append("\": ").append(i);
    }
    return sb.append('}').toString();
  }

  @Test
  void cn62_extraConfigNamedMapToleratesSurplusKeys() {
    // 167 names = the 166 expected plus one surplus: read by name, the surplus ignored.
    String models = "{\"PlutusV1\": " + namedV1(167) + "}";
    long[] v1 = GenesisParamInputs.extraCostModels(extra(models), false).get(CostModels.PLUTUS_V1);
    assertEquals(166, v1.length);
    for (int i = 0; i < 166; i++) {
      assertEquals(i, v1[i], "value " + i);
    }
    // (+) the exact 166 is unchanged.
    assertEquals(
        166,
        GenesisParamInputs.extraCostModels(extra("{\"PlutusV1\": " + namedV1(166) + "}"), false)
            .get(CostModels.PLUTUS_V1)
            .length);
    // (-) fewer names than expected is still refused (a name is missing), as upstream's lookup.
    assertThrows(
        IllegalArgumentException.class,
        () -> GenesisParamInputs.extraCostModels(extra("{\"PlutusV1\": " + namedV1(165) + "}"), false));
  }

  @Test
  void cn62_theBaseCostModelStaysExact() throws Exception {
    // The strict (non-extraConfig) PlutusV1 map keeps guardNumberOfParameters: 167 is refused.
    String alonzo = LiveGenesisFiles.text("alonzo-genesis.json");
    int costModelsAt = alonzo.indexOf("\"costModels\"");
    int v1At = alonzo.indexOf("\"PlutusV1\"", costModelsAt);
    int arrStart = alonzo.indexOf('[', v1At);
    int arrEnd = alonzo.indexOf(']', arrStart);
    String strict167 = alonzo.substring(0, arrStart) + namedV1(167) + alonzo.substring(arrEnd + 1);
    assertThrows(IllegalArgumentException.class, () -> GenesisParamInputs.alonzoParams(strict167));
  }

  // ------------------------------------------------------------------------------------- CN63

  private static String alonzoWithTxMemory(String value) throws Exception {
    String json = LiveGenesisFiles.text("alonzo-genesis.json");
    assertTrue(json.contains("\"exUnitsMem\": 16500000"));
    return json.replaceFirst("\"exUnitsMem\": 16500000", "\"exUnitsMem\": " + value);
  }

  @Test
  void cn63_exUnitsAreWord64() throws Exception {
    // (+) the live value, and the Long range, are unchanged.
    assertEquals(
        16_500_000L,
        GenesisParamInputs.alonzoParams(alonzoWithTxMemory("16500000")).maxTxExUnitsMem());
    assertEquals(
        Long.MAX_VALUE,
        GenesisParamInputs.alonzoParams(alonzoWithTxMemory("9223372036854775807"))
            .maxTxExUnitsMem());
    // (+) 2^63 and 2^64-1 are valid Word64 and used to throw; held at the signed maximum.
    assertEquals(
        Long.MAX_VALUE,
        GenesisParamInputs.alonzoParams(alonzoWithTxMemory("9223372036854775808"))
            .maxTxExUnitsMem());
    assertEquals(
        Long.MAX_VALUE,
        GenesisParamInputs.alonzoParams(alonzoWithTxMemory("18446744073709551615"))
            .maxTxExUnitsMem());
    // (-) above 2^64-1, and negative, are refused.
    assertThrows(
        IllegalArgumentException.class,
        () -> GenesisParamInputs.alonzoParams(alonzoWithTxMemory("36893488147419103232")));
    assertThrows(
        IllegalArgumentException.class,
        () -> GenesisParamInputs.alonzoParams(alonzoWithTxMemory("-1")));
  }

  // ------------------------------------------------------------------------------------- CN45

  @Test
  void cn45_theRewardInverseOfFIsExactOrRefused() throws Exception {
    String live = LiveGenesisFiles.text("shelley-genesis.json");
    assertTrue(live.contains("\"activeSlotsCoeff\""));
    ShelleyGenesis g = ShelleyGenesis.parse(live);
    long inverse = g.slotCoeffInverse(); // (+) the live f is 1/n
    assertTrue(inverse >= 1);
    // (-) f = 0.03 truncated 1/f to 33 and ran every reward calculation wrong; now refused.
    String f03 = live.replaceFirst("\"activeSlotsCoeff\"\\s*:\\s*[0-9.eE+-]+", "\"activeSlotsCoeff\": 0.03");
    ShelleyGenesis odd = ShelleyGenesis.parse(f03);
    assertThrows(IllegalStateException.class, odd::slotCoeffInverse);
    // (regression) f = 0.25 is 1/4: exact.
    String f25 = live.replaceFirst("\"activeSlotsCoeff\"\\s*:\\s*[0-9.eE+-]+", "\"activeSlotsCoeff\": 0.25");
    assertEquals(4L, ShelleyGenesis.parse(f25).slotCoeffInverse());
  }
}
