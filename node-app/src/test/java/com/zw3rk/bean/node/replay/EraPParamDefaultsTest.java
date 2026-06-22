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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import org.junit.jupiter.api.Test;

/** P3a (#51): the scalar params each era hard fork introduces, parsed from the era genesis. */
final class EraPParamDefaultsTest {

  @Test
  void parsesAlonzoScalarAdditions() {
    // The shape of the real Preprod alonzo-genesis (cost models etc. present but ignored here).
    String json =
        "{ \"lovelacePerUTxOWord\": 34482, \"maxValueSize\": 5000,"
            + " \"collateralPercentage\": 150, \"maxCollateralInputs\": 3, \"costModels\": {} }";

    Map<String, Long> s = EraPParamDefaults.alonzoScalars(json);

    assertEquals(5000L, s.get("maxValueSize"));
    assertEquals(150L, s.get("collateralPercentage"));
    assertEquals(3L, s.get("maxCollateralInputs"));
  }

  @Test
  void parsesConwayGovernanceScalarAdditions() {
    String json =
        """
        { "committeeMinSize": 7, "committeeMaxTermLength": 146,
          "govActionLifetime": 6, "govActionDeposit": 100000000000,
          "dRepDeposit": 500000000, "dRepActivity": 20,
          "minFeeRefScriptCostPerByte": 15, "committee": {}, "constitution": {} }
        """;

    Map<String, Long> s = EraPParamDefaults.conwayScalars(json);

    assertEquals(7L, s.get("committeeMinSize"));
    assertEquals(146L, s.get("committeeMaxTermLength"));
    assertEquals(6L, s.get("govActionLifetime"));
    assertEquals(100_000_000_000L, s.get("govActionDeposit"), "large deposit stays exact (Long)");
    assertEquals(500_000_000L, s.get("dRepDeposit"));
    assertEquals(20L, s.get("dRepActivity"));
  }

  @Test
  void mergedIntoPParamsStateCompletesTheConwayScalarSurface() {
    // Shelley seed has the early scalars; Alonzo + Conway HFs add the rest -> the full cert surface.
    PParamsState s =
        new PParamsState(Map.of("txFeePerByte", 44L), 6, 0)
            .withScalars(
                EraPParamDefaults.alonzoScalars(
                    "{ \"maxValueSize\": 5000, \"collateralPercentage\": 150,"
                        + " \"maxCollateralInputs\": 3 }"))
            .withScalars(
                EraPParamDefaults.conwayScalars(
                    "{ \"committeeMinSize\": 7, \"committeeMaxTermLength\": 146,"
                        + " \"govActionLifetime\": 6, \"govActionDeposit\": 100000000000,"
                        + " \"dRepDeposit\": 500000000, \"dRepActivity\": 20 }"));

    assertEquals(44L, s.scalar("txFeePerByte").orElseThrow(), "Shelley seed retained");
    assertEquals(5000L, s.scalar("maxValueSize").orElseThrow(), "Alonzo addition");
    assertEquals(100_000_000_000L, s.scalar("govActionDeposit").orElseThrow(), "Conway addition");
    assertEquals(20L, s.scalar("dRepActivity").orElseThrow(), "Conway addition");
  }
}
