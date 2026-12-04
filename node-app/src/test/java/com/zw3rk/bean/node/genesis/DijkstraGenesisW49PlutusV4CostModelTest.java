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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.GenesisPParams;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.plutus.uplc.CostModel;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder;
import java.io.IOException;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/**
 * The re-tagged rc-2026w49 (ouroboros-leios {@code f29ddfb0e}, cardano-ledger {@code 7e72138b4},
 * fa5547e6f "PlutusV4 genesis cost models take all 369 parameters of plutus 1.73"): {@code
 * costModelInitParamCount PlutusV4} is 369, and the ledger parses the genesis array strictly
 * ({@code guardNumberOfParameters}). rc-2026w42 keeps 251. The vendored upstream document {@code
 * /genesis/musashi-w49/dijkstra-genesis.json} is the positive oracle.
 */
final class DijkstraGenesisW49PlutusV4CostModelTest {

  private static final String UPSTREAM = "/genesis/musashi-w49/dijkstra-genesis.json";
  private static final String W42 = "/genesis/synthetic-dijkstra-genesis-w41.json";
  private static final java.util.regex.Pattern V4_MODEL =
      java.util.regex.Pattern.compile("\"plutusV4CostModel\"\\s*:\\s*\\[[^\\]]*\\]");

  /** (+) The upstream document carries 369 values, is W49, and its first 251 are the old vector. */
  @Test
  void theUpstreamDocumentCarriesAllThreeHundredSixtyNineParameters() throws IOException {
    DijkstraGenesis g = DijkstraGenesis.parse(W49GenesisFixtures.resource(UPSTREAM));
    assertEquals(LeiosPrototype.W49, g.prototype());
    List<Long> v4 = g.w41().orElseThrow().plutusV4CostModel();
    assertEquals(369, v4.size());
    assertEquals(369, CostModelParamOrder.count(CostModelParamOrder.PlutusLanguage.PLUTUS_V3));
    // The 251 values the previous document carried are its prefix, in the same positions.
    assertEquals(List.of(1006041L, 43623L, 251L, 0L, 1L), v4.subList(246, 251));
  }

  /** (+) The boot path hands the full 369-value vector on as cost model 3. */
  @Test
  void theBootInputsCarryTheFullVector() throws IOException {
    GenesisPParams.Dijkstra d = GenesisParamInputs.dijkstra(W49GenesisFixtures.resource(UPSTREAM));
    assertEquals(369, d.plutusV4CostModel().length);
  }

  /** (−) A W49 document with the previous 251 values is refused: the ledger parses strictly. */
  @Test
  void aW49DocumentWithTheOldTwoHundredFiftyOneValuesIsRefused() throws IOException {
    String json = withV4(W49GenesisFixtures.resource(UPSTREAM), 251);
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> DijkstraGenesis.parse(json));
    assertTrue(e.getMessage().contains("exactly 369"), e.getMessage());
  }

  /** (−) Another length is refused too, one either side of 369. */
  @Test
  void aW49DocumentOfAnotherLengthIsRefused() throws IOException {
    for (int n : new int[] {0, 297, 368, 370}) {
      String json = withV4(W49GenesisFixtures.resource(UPSTREAM), n);
      assertThrows(
          IllegalArgumentException.class, () -> DijkstraGenesis.parse(json), "length " + n);
    }
  }

  /** (−) Regression: a W42 document keeps 251 and refuses 369. */
  @Test
  void aW42DocumentKeepsTwoHundredFiftyOneAndRefusesThreeHundredSixtyNine() throws IOException {
    String w42 = W49GenesisFixtures.resource(W42);
    DijkstraGenesis ok = DijkstraGenesis.parse(w42);
    assertEquals(LeiosPrototype.W42, ok.prototype());
    assertEquals(251, ok.w41().orElseThrow().plutusV4CostModel().size());
    String json = withV4(w42, 369);
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> DijkstraGenesis.parse(json));
    assertTrue(e.getMessage().contains("exactly 251"), e.getMessage());
  }

  /**
   * (+) Phase 2 builds a cost model from the full 369-value vector under the Dijkstra variant (PV
   * 12), and the vector's first 251 coefficients keep their meaning.
   */
  @Test
  void phase2BuildsACostModelFromTheFullVector() throws IOException {
    long[] v4 =
        DijkstraGenesis.parse(W49GenesisFixtures.resource(UPSTREAM))
            .w41()
            .orElseThrow()
            .plutusV4CostModel()
            .stream()
            .mapToLong(Long::longValue)
            .toArray();
    CostModelFromFlat.CostModelTemplate template =
        CostModelFromFlat.CostModelTemplate.forLanguageAndProtocol(
            CostModelParamOrder.PlutusLanguage.PLUTUS_V3, 12);
    assertDoesNotThrow(
        () -> CostModel.fromFlatList(CostModelParamOrder.PlutusLanguage.PLUTUS_V3, v4, template));
  }

  /** (+/−) The object form of a V4 model follows the armed generation (369 vs 251 names). */
  @Test
  void theNamedFormOfTheV4ModelFollowsTheArmedGeneration() {
    List<String> names = CostModelParamOrder.names(CostModelParamOrder.PlutusLanguage.PLUTUS_V3);
    String full = named(names, 369);
    String old = named(names, 251);
    try {
      LeiosPrototype.resetForTesting();
      assertEquals(251, GenesisParamInputs.extraCostModels(extra(old)).get(3).length);
      assertThrows(
          IllegalArgumentException.class, () -> GenesisParamInputs.extraCostModels(extra(full)));
      LeiosPrototype.resetForTesting();
      LeiosPrototype.arm(LeiosPrototype.W49);
      assertEquals(369, GenesisParamInputs.extraCostModels(extra(full)).get(3).length);
      assertThrows(
          IllegalArgumentException.class, () -> GenesisParamInputs.extraCostModels(extra(old)));
    } finally {
      LeiosPrototype.resetForTesting();
    }
  }

  private static String extra(String v4Object) {
    return "{\"extraConfig\": {\"costModels\": {\"PlutusV4\": " + v4Object + "}}}";
  }

  private static String named(List<String> names, int n) {
    return IntStream.range(0, n)
        .mapToObj(i -> "\"" + names.get(i) + "\": " + (i + 1))
        .collect(Collectors.joining(", ", "{", "}"));
  }

  /** {@code json} with its {@code plutusV4CostModel} replaced by {@code n} ones. */
  private static String withV4(String json, int n) {
    String array =
        IntStream.range(0, n).mapToObj(i -> "1").collect(Collectors.joining(", ", "[", "]"));
    return V4_MODEL
        .matcher(json)
        .replaceFirst(java.util.regex.Matcher.quoteReplacement("\"plutusV4CostModel\": " + array));
  }
}
