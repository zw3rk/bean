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
import com.zw3rk.bean.node.genesis.BirthEra;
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
 * (pinned hash {@code 079b7833…b6ce654b2} in the 12.0.0 mainnet config) and the playground
 * genesis from {@code input-output-hk/cardano-playground} {@code
 * docs/environments-pre/dijkstra/dijkstra-genesis.json} (pinned hash {@code ad58e282…470f05d7904e4601}
 * in its config; a pre-12.0 W42-schema document, bundled as {@code playground-dijkstra-genesis.json}
 * — no post-12.0 Preview/Preprod W49 genesis is published in the cardano-node tag).
 */
final class Node12ConfigV5GenesisTest {

  private static final String MAINNET_HASH =
      "079b78337d60d2a6b384fda58d1a5bf30582996ffb1f40b75a9d346b6ce654b2";
  private static final String PLAYGROUND_HASH =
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
                + PLAYGROUND_HASH
                + "\"}}}",
            "config.json");
    assertEquals(4, cfg.formatVersion());
    assertEquals(Optional.of("dijkstra-genesis.json"), cfg.dijkstraGenesisFileValue());
    assertEquals(Optional.of(PLAYGROUND_HASH), cfg.dijkstraGenesisHashValue());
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
  void bundledPlaygroundGenesisMatchesItsPinnedHashAndParses() throws Exception {
    byte[] bytes = resource("/genesis/playground-dijkstra-genesis.json");
    assertEquals(PLAYGROUND_HASH, hex(bytes), "byte-identical to the playground genesis");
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

  /**
   * P1-2: the official cardano-node 12.0.0 {@code mainnet-config.json} shape — EVERY {@code
   * *GenesisFile}/{@code *GenesisHash} under {@code Configuration.Protocol}, nothing at the top
   * level — resolves and hash-verifies end to end through {@code Protocol} precedence.
   */
  @Test
  void fullFormat5MainnetShapeResolvesAndVerifiesEveryGenesis(@TempDir Path dir) throws Exception {
    String[][] eras = {
      {"Shelley", "mainnet-shelley-genesis.json"},
      {"Byron", "mainnet-byron-genesis.json"},
      {"Alonzo", "mainnet-alonzo-genesis.json"},
      {"Conway", "mainnet-conway-genesis.json"},
      {"Dijkstra", "mainnet-dijkstra-genesis.json"},
    };
    StringBuilder protocol = new StringBuilder();
    for (String[] era : eras) {
      byte[] bytes = ("{\"era\":\"" + era[0] + "\"}").getBytes(StandardCharsets.UTF_8);
      Files.write(dir.resolve(era[1]), bytes);
      if (!protocol.isEmpty()) {
        protocol.append(", ");
      }
      protocol
          .append('"')
          .append(era[0])
          .append("GenesisFile\": \"")
          .append(era[1])
          .append("\", \"")
          .append(era[0])
          .append("GenesisHash\": \"")
          .append(hex(bytes))
          .append('"');
    }
    Path configPath = dir.resolve("config.json");
    Files.writeString(
        configPath,
        "{\"Version\": 5, \"Configuration\": {\"Protocol\": {" + protocol + "}}}");
    NodeConfigFile cfg = NodeConfigFile.read(configPath, null);
    assertTrue(cfg.loaded(), cfg.problem());
    assertEquals(5, cfg.formatVersion());

    Path shelley = dir.resolve("mainnet-shelley-genesis.json");
    for (String[] era : eras) {
      String fileKey = era[0] + "GenesisFile";
      String hashKey = era[0] + "GenesisHash";
      assertEquals(
          dir.resolve(era[1]),
          cfg.resolveGenesisFile(fileKey, era[1], shelley),
          fileKey + " resolves from Configuration.Protocol");
      byte[] read = cfg.readGenesisBytes(fileKey, era[1], shelley, hashKey);
      assertEquals(hex(read), cfg.protocolTextValue(hashKey).orElseThrow(), hashKey);
    }
    // Hash verification is not silently skipped on the v5 shape: a mismatched pin fails closed.
    assertThrows(
        NodeConfigFile.GenesisHashMismatchException.class,
        () ->
            NodeConfigFile.verifyGenesisHash(
                cfg,
                NodeConfigFile.SHELLEY_GENESIS_HASH,
                "{\"era\":\"Shelley\",\"tampered\":true}".getBytes(StandardCharsets.UTF_8),
                "mainnet-shelley-genesis.json"));
  }

  @Test
  void v5DijkstraFileIsNotPairedWithAStaleV4TestingHash() {
    NodeConfigFile cfg =
        NodeConfigFile.parse(
            "{\"Version\": 5, \"Configuration\": {"
                + "\"Protocol\": {\"DijkstraGenesisFile\": \"v5.json\"}, "
                + "\"Testing\": {\"DijkstraGenesisHash\": \""
                + "00".repeat(32)
                + "\"}}}",
            "config.json");
    assertEquals(Optional.of("v5.json"), cfg.dijkstraGenesisFileValue());
    assertEquals(
        Optional.empty(),
        cfg.dijkstraGenesisHashValue(),
        "a format-5 file takes only a format-5 hash; the stale Testing pin is not its hash");
  }

  @Test
  void v4TestingLocationFiresTheDeprecationWarning() {
    NodeConfigFile.resetLegacyLocationWarningForTesting();
    // The node's System.Logger backend (BeanConsoleLogger) writes WARNING+ to System.err,
    // resolved lazily per call — redirecting it is the project's capture idiom (a JUL
    // handler sees nothing: the finder never routes there).
    java.io.ByteArrayOutputStream errBuf = new java.io.ByteArrayOutputStream();
    java.io.PrintStream savedErr = System.err;
    try {
      System.setErr(new java.io.PrintStream(errBuf, true, StandardCharsets.UTF_8));
      NodeConfigFile cfg =
          NodeConfigFile.parse(
              "{\"Version\": 4, \"Configuration\": {\"Testing\": {"
                  + "\"DijkstraGenesisFile\": \"dijkstra-genesis.json\"}}}",
                  "config.json");
      assertEquals(Optional.of("dijkstra-genesis.json"), cfg.dijkstraGenesisFileValue());
    } finally {
      System.setErr(savedErr);
    }
    String logged = errBuf.toString(StandardCharsets.UTF_8);
    assertTrue(
        logged.contains("format 4"),
        "the once-per-process v4 deprecation WARNING fired: " + logged);
  }

  @Test
  void birthEraReadsTheTestingSectionSchedule() {
    // The playground 12.0.0 shape: Test*HardForkAtEpoch under Configuration.Testing, all zero
    // through Conway, shelley major 9 (Conway-born).
    NodeConfigFile cfg =
        NodeConfigFile.parse(
            "{\"Version\": 5, \"Configuration\": {\"Testing\": {"
                + "\"TestShelleyHardForkAtEpoch\": 0, \"TestAllegraHardForkAtEpoch\": 0,"
                + " \"TestMaryHardForkAtEpoch\": 0, \"TestAlonzoHardForkAtEpoch\": 0,"
                + " \"TestBabbageHardForkAtEpoch\": 0, \"TestConwayHardForkAtEpoch\": 0}}}",
            "config.json");
    assertTrue(BirthEra.isScheduled(cfg.keys()));
    var verdict = BirthEra.infer(cfg.keys(), 9);
    assertTrue(verdict.birth().isPresent(), verdict.refusal());
    assertEquals(
        com.zw3rk.bean.network.protocols.era.Era.CONWAY, verdict.birth().orElseThrow());
  }
}
