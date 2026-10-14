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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.DijkstraW41Parameters;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * LF4 (w41 step 7a): the initial rc-2026w41 parameters come from {@code dijkstra-genesis.json}.
 *
 * <p>The rule, cardano-ledger {@code 505fa72260632fca6df33e18e18719730bf9a460}: the Conway to
 * Dijkstra translation is {@code upgradePParams dgUpgradePParams} ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Translation.hs:87-88}), and {@code
 * upgradeDijkstraPParams} copies each of the eight genesis values into the parameters ({@code
 * Dijkstra/PParams.hs:593-599, :657-664}); the array writes them as entries 46-53 ({@code
 * :741-795}). The genesis is read with {@code .:} at {@code :460-467}. The pin {@code a8202cd7f3}
 * and the relays' {@code cardano-ledger-conway-1.22.1.0} have no such keys. Values: ouroboros-leios
 * {@code rc-2026w41} {@code demo/proto-devnet/config/genesis/dijkstra-genesis.json} (the fixture)
 * and cardano-node {@code 715b8d2a} {@code
 * cardano-node/test/cardano-config-compare/config/dijkstra-genesis.json}.
 */
final class DijkstraGenesisW41PParamsTest {

  private static final HexFormat HEX = HexFormat.of();

  private static String w41() throws IOException {
    try (InputStream in =
        DijkstraGenesisW41PParamsTest.class.getResourceAsStream(
            "/genesis/synthetic-dijkstra-genesis-w41.json")) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static String entries(String json) {
    DijkstraW41Parameters.Values values =
        DijkstraGenesis.parse(json).w41().orElseThrow().pparamsValues();
    StringBuilder sb = new StringBuilder();
    for (byte[] entry : DijkstraW41Parameters.arrayEntries(values)) {
      sb.append(HEX.formatHex(entry)).append(' ');
    }
    return sb.toString().trim();
  }

  private static String configCompare() throws IOException {
    return w41()
        .replace("\"perasMinCandidateBlockAge\": 0", "\"perasMinCandidateBlockAge\": 90")
        .replace("\"perasHealingFactor\": 1", "\"perasHealingFactor\": 0.5")
        .replace("\"perasCertBoost\": 0", "\"perasCertBoost\": 15")
        .replace("\"perasTargetCommitteeSize\": 0", "\"perasTargetCommitteeSize\": 800")
        .replace("\"perasBootstrapRound\": null", "\"perasBootstrapRound\": 0")
        .replace(
            "\"perasQuorumThresholdSafetyMargin\": 0",
            "\"perasQuorumThresholdSafetyMargin\": 0.05");
  }

  /** (+) The proto-devnet genesis: 0, 1, 0, 0, null, 0, 0, 0. */
  @Test
  void theProtoDevnetGenesisGivesItsEntries() throws IOException {
    assertEquals("00 d81e820101 00 00 80 d81e820001 00 00", entries(w41()));
  }

  /** (+) The config-compare genesis: 90, 0.5, 15, 800, 0, 0.05, 0, 0. */
  @Test
  void theConfigCompareGenesisGivesItsEntries() throws IOException {
    String json = configCompare();
    assertEquals("185a d81e820102 0f 190320 8100 d81e820114 00 00", entries(json));
  }

  /**
   * (-) A healing factor the genesis reader takes but no {@code PositiveInterval} holds (below
   * {@code 1 % 10^19}, {@code BaseTypes.hs:505-510}) gives no parameters.
   */
  @Test
  void aHealingFactorBelowThePositiveBoundGivesNoParameters() throws IOException {
    String json = w41().replace("\"perasHealingFactor\": 1", "\"perasHealingFactor\": 1e-20");
    DijkstraGenesis.W41GenesisParams p = DijkstraGenesis.parse(json).w41().orElseThrow();
    assertThrows(IllegalArgumentException.class, p::pparamsValues);
  }
}
