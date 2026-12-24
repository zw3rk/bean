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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.node.genesis.DijkstraGenesis;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * cardano-node 12.0.0 ({@code #6819} cardano-config v5, {@code #6821} Dijkstra genesis read
 * without {@code ExperimentalHardForksEnabled}): {@code DijkstraGenesisFile}/{@code
 * DijkstraGenesisHash} live under {@code Configuration.Protocol} in format 5; format 4 put them
 * under {@code Configuration.Testing}, which bean still accepts (with a deprecation warning),
 * matching cardano-config 5's migration of older documents. Pins the bundled official genesis
 * files byte-for-byte by their Blake2b-256 hashes: mainnet from {@code
 * IntersectMBO/cardano-node@12.0.0/configuration/cardano/mainnet-dijkstra-genesis.json}
 * (pinned hash {@code 079b7833…b6ce654b2} in the 12.0.0 mainnet config) and the Preview-environment
 * genesis from {@code input-output-hk/cardano-playground} {@code
 * docs/environments-pre/dijkstra/dijkstra-genesis.json} (pinned hash {@code ad58e282…470f05d7904e4601}
 * in its config; no post-12.0 Preview/Preprod genesis is published in the cardano-node tag).
 */
final class Node12ConfigV5GenesisTest {

  private static final String MAINNET_HASH =
      "079b78337d60d2a6b384fda58d1a5bf30582996ffb1f40b75a9d346b6ce654b2";
  private static final String PREVIEW_HASH =
      "ad58e282eff1f48c241faf6319f88ed54843821627a6be69470f05d7904e4601";

  private static byte[] resource(String name) throws Exception {
    try (InputStream in = Node12ConfigV5GenesisTest.class.getResourceAsStream(name)) {
      if (in == null) {
        throw new AssertionError("missing bundled resource " + name);
      }
      return in.readAllBytes();
    }
  }

  private static String hex(byte[] b) {
    return HexFormat.of().formatHex(com.zw3rk.bean.crypto.Blake2b.hash256(b));
  }

  @Test
  void format5ProtocolLocationIsRead() {
    NodeConfigFile cfg =
        NodeConfigFile.parse(
            "{\"Version\": 5, \"Configuration\": {\"Protocol\": {"
                + "\"DijkstraGenesisFile\": \"mainnet-dijkstra-genesis.json\", "
                + "\"DijkstraGenesisHash\": \""
                + MAINNET_HASH
                + "\"}}}",
            "config.json");
    assertEquals(5, cfg.formatVersion());
    assertEquals(
        Optional.of("mainnet-dijkstra-genesis.json"), cfg.dijkstraGenesisFileValue());
    assertEquals(Optional.of(MAINNET_HASH), cfg.dijkstraGenesisHashValue());
  }

  @Test
  void format4TestingLocationStillLoads() {
    NodeConfigFile cfg =
        NodeConfigFile.parse(
            "{\"Version\": 4, \"Configuration\": {\"Testing\": {"
                + "\"DijkstraGenesisFile\": \"dijkstra-genesis.json\", "
                + "\"DijkstraGenesisHash\": \""
                + PREVIEW_HASH
                + "\"}}}",
            "config.json");
    assertEquals(4, cfg.formatVersion());
    assertEquals(Optional.of("dijkstra-genesis.json"), cfg.dijkstraGenesisFileValue());
    assertEquals(Optional.of(PREVIEW_HASH), cfg.dijkstraGenesisHashValue());
  }

  @Test
  void protocolWinsWhenBothSectionsCarryTheKeys() {
    NodeConfigFile cfg =
        NodeConfigFile.parse(
            "{\"Version\": 5, \"Configuration\": {"
                + "\"Protocol\": {\"DijkstraGenesisFile\": \"v5.json\"}, "
                + "\"Testing\": {\"DijkstraGenesisFile\": \"v4.json\"}}}",
            "config.json");
    assertEquals(Optional.of("v5.json"), cfg.dijkstraGenesisFileValue());
  }

  @Test
  void flatTopLevelKeysStillResolve() {
    NodeConfigFile cfg =
        NodeConfigFile.parse("{\"DijkstraGenesisFile\": \"flat.json\"}", "config.json");
    assertEquals(-1, cfg.formatVersion());
    assertEquals(Optional.of("flat.json"), cfg.dijkstraGenesisFileValue());
  }

  @Test
  void bundledMainnetGenesisMatchesThePinned12_0_0HashAndParses() throws Exception {
    byte[] bytes = resource("/genesis/mainnet-dijkstra-genesis.json");
    assertEquals(MAINNET_HASH, hex(bytes), "byte-identical to cardano-node@12.0.0 mainnet file");
    DijkstraGenesis genesis =
        DijkstraGenesis.parse(new String(bytes, StandardCharsets.UTF_8));
    assertEquals(LeiosPrototype.W49, genesis.prototype());
    assertEquals(600L, genesis.leios().orElseThrow().committeeSize());
    assertEquals(
        369, genesis.w41().orElseThrow().plutusV4CostModel().size(), "the W49 cost model");
  }

  @Test
  void bundledPreviewGenesisMatchesItsPinnedHashAndParses() throws Exception {
    byte[] bytes = resource("/genesis/preview-dijkstra-genesis.json");
    assertEquals(PREVIEW_HASH, hex(bytes), "byte-identical to the playground Preview genesis");
    DijkstraGenesis genesis =
        DijkstraGenesis.parse(new String(bytes, StandardCharsets.UTF_8));
    assertEquals(LeiosPrototype.W42, genesis.prototype());
    assertEquals(900L, genesis.leios().orElseThrow().committeeSize());
  }

  @Test
  void declaredHashVerifiesBothFormatsAndMismatchFailsClosed() throws Exception {
    byte[] mainnet = resource("/genesis/mainnet-dijkstra-genesis.json");
    NodeConfigFile v5 =
        NodeConfigFile.parse(
            "{\"Version\": 5, \"Configuration\": {\"Protocol\": {\"DijkstraGenesisHash\": \""
                + MAINNET_HASH
                + "\"}}}",
            "config.json");
    v5.verifyDijkstraGenesisHash(mainnet, "mainnet-dijkstra-genesis.json"); // does not throw

    NodeConfigFile v4bad =
        NodeConfigFile.parse(
            "{\"Version\": 4, \"Configuration\": {\"Testing\": {\"DijkstraGenesisHash\": \""
                + "00".repeat(32)
                + "\"}}}",
            "config.json");
    assertThrows(
        NodeConfigFile.GenesisHashMismatchException.class,
        () -> v4bad.verifyDijkstraGenesisHash(mainnet, "mainnet-dijkstra-genesis.json"));
  }

  @Test
  void readSiblingResolvesThroughAFormat5Config(@TempDir Path dir) throws Exception {
    byte[] mainnet = resource("/genesis/mainnet-dijkstra-genesis.json");
    Files.write(dir.resolve("custom-dijkstra.json"), mainnet);
    Path configPath = dir.resolve("config.json");
    Files.writeString(
        configPath,
        "{\"Version\": 5, \"Configuration\": {\"Protocol\": {"
            + "\"DijkstraGenesisFile\": \"custom-dijkstra.json\", "
            + "\"DijkstraGenesisHash\": \""
            + MAINNET_HASH
            + "\"}}}");
    NodeConfigFile cfg = NodeConfigFile.read(configPath, null);
    assertTrue(cfg.loaded(), cfg.problem());

    Optional<DijkstraGenesis> read =
        DijkstraGenesis.readSibling(dir.resolve("shelley-genesis.json"), cfg);
    assertTrue(read.isPresent(), "the format-5 named file is read");
    assertEquals(600L, read.get().leios().orElseThrow().committeeSize());
  }
}
