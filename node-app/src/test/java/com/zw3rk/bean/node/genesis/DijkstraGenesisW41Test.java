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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * LF4a (w41 batch 1): the generation a {@code dijkstra-genesis.json} declares, now that a third
 * shape exists. Before this, a w41 genesis was read as W36 with no error: the reader counted only
 * the nine Leios keys and ignored the rest.
 *
 * <p>The rule is upstream's {@code FromJSON (UpgradeDijkstraPParams Identity era)}, which parses
 * every key with {@code .:} (REQUIRED) except {@code maxPledgeLeverage} ({@code .:?}):
 *
 * <ul>
 *   <li>rc-2026w41, cardano-ledger {@code 505fa72260632fca6df33e18e18719730bf9a460} {@code
 *       eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:442-468}: the w36 keys plus eight
 *       more, {@code perasMinCandidateBlockAge}, {@code perasHealingFactor}, {@code
 *       perasCertBoost}, {@code perasTargetCommitteeSize}, {@code perasBootstrapRound} (key
 *       required, value {@code StrictMaybe Word32}, so {@code null} is allowed), {@code
 *       perasQuorumThresholdSafetyMargin}, {@code refInputsCostPerMultiAssetPolicy}, {@code
 *       refInputsCostPerDatumByte}.
 *   <li>the live w40a line, cardano-ledger {@code d93c6546} {@code PParams.hs:361-379}, and bean's
 *       pin {@code a8202cd7f3} at the same lines: the four ref-script keys, {@code minPoolMargin},
 *       {@code plutusV4CostModel} and the nine Leios keys, none of the eight.
 *   <li>{@code cardano-ledger-conway-1.22.1.0} {@code PParams.hs:261-267}: the four ref-script keys
 *       only (the w35 shape).
 * </ul>
 *
 * So the eight keys mark w41 as a GROUP, exactly as the nine Leios keys mark w36: a file carrying
 * some of them is a corrupt config, not a w36 file, and a file carrying them without the nine Leios
 * keys is neither generation. Inputs are hand-built ({@code synthetic-dijkstra-genesis-w41.json}:
 * the w36 fixture plus the eight keys with the values of the rc-2026w41 proto-devnet genesis); the
 * upstream proto-devnet file itself is read from its checkout when one is present, never vendored.
 */
final class DijkstraGenesisW41Test {

  /**
   * Root of the upstream checkouts the w41 delta read ({@code reports/leios-w41-delta.md}, "Pins
   * read"): {@code -Dbean.leios.w41.upstream}, else {@code BEAN_LEIOS_W41_UPSTREAM}, else {@code
   * ~/Projects/iohk/bean-agent-work/leios-w41-upstream/_wt}. Absent on a build host, where the
   * hand-built cases carry the proof. The ouroboros-leios checkout has no licence, so its files are
   * read in place and never vendored.
   */
  static final Path UPSTREAM = upstreamRoot();

  static Path upstreamRoot() {
    String dir = System.getProperty("bean.leios.w41.upstream");
    if (dir == null || dir.isBlank()) {
      dir = System.getenv("BEAN_LEIOS_W41_UPSTREAM");
    }
    if (dir == null || dir.isBlank()) {
      return Path.of(
          System.getProperty("user.home"), "Projects/iohk/bean-agent-work/leios-w41-upstream/_wt");
    }
    return Path.of(dir);
  }

  private static String fixture(String name) throws IOException {
    try (InputStream in = DijkstraGenesisW41Test.class.getResourceAsStream("/genesis/" + name)) {
      if (in == null) {
        throw new IllegalStateException("fixture /genesis/" + name + " not found");
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static String w41() throws IOException {
    return fixture("synthetic-dijkstra-genesis-w41.json");
  }

  /**
   * {@code json} with the line naming {@code key} removed (every fixture key is on its own line).
   */
  private static String without(String json, String key) {
    String out =
        String.join("\n", json.lines().filter(l -> !l.contains("\"" + key + "\"")).toList());
    assertTrue(out.length() < json.length(), "the fixture carries " + key);
    return out;
  }

  // ---- red: the w41 shape is recognised, never read as W36 -----------------------------------

  /** (−) A genesis with all nine Leios keys and all eight w41 keys declares W42, not W36. */
  @Test
  void a24KeyGenesisIsRecognisedAsW42() throws IOException {
    DijkstraGenesis g = DijkstraGenesis.parse(w41());
    assertEquals("W42", g.prototype().name(), "a 24-key genesis must not be read as W36");
    assertEquals(
        "W42",
        DijkstraGenesis.recognisedPrototype(w41()).orElseThrow().name(),
        "the registration tool's positive recognition names W42 too");
  }

  /** (−) Seven of the eight w41 keys: refused, naming the missing one. */
  @Test
  void sevenOfTheEightW41KeysAreRefusedByName() throws IOException {
    String sevenOfEight = without(w41(), "perasBootstrapRound");
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> DijkstraGenesis.parse(sevenOfEight));
    assertTrue(e.getMessage().contains("perasBootstrapRound"), e.getMessage());
  }

  /** (−) One w41 key in an otherwise w36 genesis: refused, not read as W36. */
  @Test
  void oneW41KeyInAW36GenesisIsRefused() throws IOException {
    String w36PlusOne =
        fixture("synthetic-dijkstra-genesis-w36.json")
            .replace("\"minPoolMargin\": 0,", "\"minPoolMargin\": 0,\n  \"perasCertBoost\": 15,");
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> DijkstraGenesis.parse(w36PlusOne));
    assertTrue(e.getMessage().contains("perasHealingFactor"), e.getMessage());
  }

  /** (−) The eight w41 keys without the nine Leios keys: neither generation, refused. */
  @Test
  void theW41KeysWithoutTheLeiosKeysAreRefused() throws IOException {
    String w35PlusEight =
        """
        { "maxRefScriptSizePerBlock": 1048576
        , "maxRefScriptSizePerTx": 204800
        , "refScriptCostMultiplier": 1.2
        , "refScriptCostStride": 25600
        , "perasMinCandidateBlockAge": 0
        , "perasHealingFactor": 1
        , "perasCertBoost": 0
        , "perasTargetCommitteeSize": 0
        , "perasBootstrapRound": null
        , "perasQuorumThresholdSafetyMargin": 0
        , "refInputsCostPerMultiAssetPolicy": 0
        , "refInputsCostPerDatumByte": 0
        }
        """;
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> DijkstraGenesis.parse(w35PlusEight));
    assertTrue(e.getMessage().contains("leiosCommitteeSize"), e.getMessage());
  }

  // ---- the valid neighbours: a 16-key genesis parses but declares no generation ----------

  /** (+) The live w40a shape (16 keys, {@code maxPledgeLeverage: null}) declares no generation. */
  @Test
  void theW40aShapeDeclaresNoSupportedGeneration() throws IOException {
    String w40a = fixture("synthetic-dijkstra-genesis-w36.json");
    assertTrue(w40a.contains("maxPledgeLeverage"));
    DijkstraGenesis parsed = DijkstraGenesis.parse(w40a);
    assertEquals(16, parsed.topLevelKeys());
    IllegalArgumentException e = assertThrows(IllegalArgumentException.class, parsed::prototype);
    assertTrue(e.getMessage().contains("24"), e.getMessage());
  }

  /** (−) The four ref-script keys are not a Leios generation. */
  @Test
  void theFourRefScriptKeysAreNotALeiosGeneration() throws IOException {
    String json = fixture("leios-164-dijkstra-genesis-w35.json");
    DijkstraGenesis parsed = DijkstraGenesis.parse(json);
    assertEquals(4, parsed.topLevelKeys());
    assertThrows(IllegalArgumentException.class, parsed::prototype);
    assertTrue(DijkstraGenesis.recognisedPrototype(json).isEmpty());
  }

  // ---- the upstream files, where their checkout is present ---------------------------------

  /** (−) The 24-key proto-devnet genesis, read from the upstream checkout: W42. */
  @Test
  void theUpstream24KeyProtoDevnetGenesisIsW42() throws IOException {
    Path file =
        UPSTREAM.resolve(
            "ouroboros-leios-rc-2026w41/demo/proto-devnet/config/genesis/dijkstra-genesis.json");
    assumeTrue(Files.isReadable(file), "no upstream checkout at " + file);
    assertEquals("W42", DijkstraGenesis.parse(Files.readString(file)).prototype().name());
  }

  /** (+) The live w40a testnet genesis, read from the upstream checkout: refused. */
  @Test
  void theUpstreamW40aTestnetGenesisIsRefused() throws IOException {
    Path file = UPSTREAM.resolve("ouroboros-leios-w40a/testnet/config/dijkstra-genesis.json");
    assumeTrue(Files.isReadable(file), "no upstream checkout at " + file);
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> DijkstraGenesis.parse(Files.readString(file)).prototype());
    assertTrue(e.getMessage().contains("24"), e.getMessage());
  }
}
