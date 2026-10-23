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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * LF4a (w41 batch 1): the eight rc-2026w41 genesis values are modelled, each against its upstream
 * type (cardano-ledger {@code 505fa722} {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:427-434} the field types, {@code
 * :460-467} the {@code .:} parse): {@code SlotInterval}, {@code PositiveInterval}, {@code Word16},
 * {@code Word16}, {@code StrictMaybe Word32} (so {@code null} is a value, not an absent key),
 * {@code UnitInterval}, {@code Coin}, {@code CoinPerByte}. Values from the two upstream w41 genesis
 * files the delta names: the rc-2026w41 proto-devnet (0, 1, 0, 0, null, 0, 0, 0) and cardano-node
 * {@code 715b8d2a} {@code cardano-node/test/cardano-config-compare/config/dijkstra-genesis.json}
 * (90, 0.5, 15, 800, 0, 0.05, 0, 0).
 */
final class DijkstraGenesisW41ValuesTest {

  private static String w41() throws IOException {
    try (InputStream in =
        DijkstraGenesisW41ValuesTest.class.getResourceAsStream(
            "/genesis/synthetic-dijkstra-genesis-w41.json")) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  /** {@code w41} with the value of {@code key} replaced by the JSON text {@code value}. */
  private static String with(String key, String value) throws IOException {
    String json = w41();
    String out = json.replaceFirst("(\"" + key + "\": )[^,\\n]+", "$1" + value);
    assertTrue(!out.equals(json) || json.contains("\"" + key + "\": " + value), key);
    return out;
  }

  /** (+) The proto-devnet values, {@code perasBootstrapRound: null} read as no round. */
  @Test
  void readsTheProtoDevnetValues() throws IOException {
    DijkstraGenesis g = DijkstraGenesis.parse(w41());
    assertEquals(LeiosPrototype.W42, g.prototype());
    DijkstraGenesis.W41GenesisParams p = g.w41().orElseThrow();
    assertEquals(0, p.perasMinCandidateBlockAge());
    assertEquals(Ratio.ONE, p.perasHealingFactor());
    assertEquals(0, p.perasCertBoost());
    assertEquals(0, p.perasTargetCommitteeSize());
    assertEquals(OptionalLong.empty(), p.perasBootstrapRound());
    assertEquals(Ratio.ZERO, p.perasQuorumThresholdSafetyMargin());
    assertEquals(0, p.refInputsCostPerMultiAssetPolicy());
    assertEquals(0, p.refInputsCostPerDatumByte());
    assertTrue(g.leios().isPresent(), "the nine Leios values are read as for w36");
  }

  /** (+) The config-compare values: every field away from its default. */
  @Test
  void readsTheConfigCompareValues() throws IOException {
    String json =
        w41()
            .replace("\"perasMinCandidateBlockAge\": 0", "\"perasMinCandidateBlockAge\": 90")
            .replace("\"perasHealingFactor\": 1", "\"perasHealingFactor\": 0.5")
            .replace("\"perasCertBoost\": 0", "\"perasCertBoost\": 15")
            .replace("\"perasTargetCommitteeSize\": 0", "\"perasTargetCommitteeSize\": 800")
            .replace("\"perasBootstrapRound\": null", "\"perasBootstrapRound\": 0")
            .replace(
                "\"perasQuorumThresholdSafetyMargin\": 0",
                "\"perasQuorumThresholdSafetyMargin\": 0.05")
            .replace(
                "\"refInputsCostPerMultiAssetPolicy\": 0",
                "\"refInputsCostPerMultiAssetPolicy\": 7")
            .replace("\"refInputsCostPerDatumByte\": 0", "\"refInputsCostPerDatumByte\": 3");
    DijkstraGenesis.W41GenesisParams p = DijkstraGenesis.parse(json).w41().orElseThrow();
    assertEquals(90, p.perasMinCandidateBlockAge());
    assertEquals(Ratio.of(1, 2), p.perasHealingFactor());
    assertEquals(15, p.perasCertBoost());
    assertEquals(800, p.perasTargetCommitteeSize());
    assertEquals(OptionalLong.of(0), p.perasBootstrapRound());
    assertEquals(Ratio.of(1, 20), p.perasQuorumThresholdSafetyMargin());
    assertEquals(7, p.refInputsCostPerMultiAssetPolicy());
    assertEquals(3, p.refInputsCostPerDatumByte());
  }

  /** (−) Out of each type's range: refused by name. */
  @Test
  void valuesOutsideTheirUpstreamTypesAreRefused() throws IOException {
    String[][] bad = {
      {"perasCertBoost", "65536"}, // Word16
      {"perasTargetCommitteeSize", "-1"}, // Word16
      {"perasBootstrapRound", "4294967296"}, // Word32
      {"perasBootstrapRound", "1.5"}, // not a whole number
      {"perasHealingFactor", "0"}, // PositiveInterval
      {"perasQuorumThresholdSafetyMargin", "1.5"}, // UnitInterval
      {"perasMinCandidateBlockAge", "-1"},
      {"perasMinCandidateBlockAge", "2.5"}, // a slot count, not a fraction
      {"refInputsCostPerMultiAssetPolicy", "0.5"}, // Coin
      {"refInputsCostPerDatumByte", "\"zero\""},
    };
    for (String[] kv : bad) {
      String json = with(kv[0], kv[1]);
      IllegalArgumentException e =
          assertThrows(
              IllegalArgumentException.class,
              () -> DijkstraGenesis.parse(json),
              kv[0] + " = " + kv[1]);
      assertTrue(e.getMessage().contains(kv[0]), e.getMessage());
    }
  }

  /** (+) The edges of each range are values. */
  @Test
  void theEdgesOfEachRangeAreAccepted() throws IOException {
    DijkstraGenesis.W41GenesisParams p =
        DijkstraGenesis.parse(
                with("perasCertBoost", "65535")
                    .replace("\"perasBootstrapRound\": null", "\"perasBootstrapRound\": 4294967295")
                    .replace(
                        "\"perasQuorumThresholdSafetyMargin\": 0",
                        "\"perasQuorumThresholdSafetyMargin\": 1"))
            .w41()
            .orElseThrow();
    assertEquals(65_535, p.perasCertBoost());
    assertEquals(OptionalLong.of(4_294_967_295L), p.perasBootstrapRound());
    assertEquals(Ratio.ONE, p.perasQuorumThresholdSafetyMargin());
  }

  /** The operator banner names a 24-key document rc-2026w42. */
  @Test
  void theBannerNamesRc2026w42() throws IOException {
    String banner = DijkstraGenesis.parse(w41()).describe(1000, 90_112);
    assertTrue(banner.startsWith("rc-2026w42"), banner);
    assertFalse(banner.startsWith("rc-2026w41"), banner);
  }
}
