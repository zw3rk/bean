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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.Test;

/**
 * Wave 2 batch IG: genesis parsing is as strict as the reference (AD133, AD134, AD135, AD136,
 * AD137, CN125, CN131), and EVERY genesis file vendored in the repository still loads (a new boot
 * refusal must never break a real network).
 */
final class Regression_audit_w2_ig_genesis_strictness {

  // ---------------------------------------------------------------- helpers

  private static String resource(String name) throws IOException {
    try (InputStream in =
        Regression_audit_w2_ig_genesis_strictness.class.getResourceAsStream(name)) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  /** The repository root: the nearest ancestor of the working directory holding ledger-conway. */
  private static Path repoRoot() {
    Path p = Path.of("").toAbsolutePath();
    while (p != null && !Files.isDirectory(p.resolve("ledger-conway/src"))) {
      p = p.getParent();
    }
    assertNotNull(p, "repository root not found");
    return p;
  }

  /** Every vendored genesis file under the source trees whose file name matches {@code kind}. */
  private static List<Path> vendored(String kind) throws IOException {
    Path root = repoRoot();
    List<Path> out = new ArrayList<>();
    for (String dir : List.of("config", "consensus/src", "ledger-conway/src", "ledger-dijkstra/src", "node-app/src")) {
      Path d = root.resolve(dir);
      if (!Files.isDirectory(d)) {
        continue;
      }
      try (Stream<Path> files = Files.walk(d)) {
        files
            .filter(Files::isRegularFile)
            .filter(
                f -> {
                  String n = f.getFileName().toString();
                  return (n.contains(kind + "-genesis") || n.equals("genesis." + kind + ".json"))
                      && (n.endsWith(".json") || n.endsWith(".json.gz"));
                })
            .forEach(out::add);
      }
    }
    return out;
  }

  private static String text(Path f) throws IOException {
    if (f.toString().endsWith(".gz")) {
      try (InputStream in = new GZIPInputStream(Files.newInputStream(f))) {
        return new String(in.readAllBytes(), StandardCharsets.UTF_8);
      }
    }
    return Files.readString(f);
  }

  // ------------------------------------------- vendored genesis files still load

  @Test
  void everyVendoredByronGenesisStillLoads() throws IOException {
    List<Path> files = vendored("byron");
    assertTrue(files.size() >= 6, "mainnet, preview, preprod, leios-164 byron genesis: " + files);
    for (Path f : files) {
      ByronGenesis g = ByronGenesis.parse(text(f));
      assertNotNull(g.txRules(), f + ": blockVersionData/txFeePolicy are readable (CN125)");
      assertTrue(g.totalGenesisLovelace() >= 0, f.toString());
    }
  }

  @Test
  void everyVendoredShelleyGenesisStillLoadsAndFundsStayBelowMaxSupply() throws IOException {
    List<Path> files = vendored("shelley");
    assertTrue(files.size() >= 10, "vendored shelley genesis files: " + files);
    for (Path f : files) {
      String json = text(f);
      ShelleyGenesis g = ShelleyGenesis.parse(json); // AD136/AD137 bounds
      long funds = ShelleyGenesisInjection.parse(json).totalInitialFunds();
      assertTrue(funds <= g.maxLovelaceSupply(), f + ": initialFunds within max supply (AD135)");
      LedgerState ls = new LedgerState();
      GenesisStakeDistribution.seedRewards( // must not refuse a real genesis
          ls, ShelleyGenesisInjection.parse(json), g.maxLovelaceSupply(), REWARD_PARAMS, 0L);
    }
  }

  @Test
  void everyVendoredConwayGenesisStillLoads() throws IOException {
    List<Path> files = vendored("conway");
    assertTrue(files.size() >= 6, "vendored conway genesis files: " + files);
    for (Path f : files) {
      assertNotNull(ConwayGenesis.parse(text(f)), f.toString()); // AD134
    }
  }

  @Test
  void everyVendoredDijkstraGenesisStillLoads() throws IOException {
    List<Path> files = vendored("dijkstra");
    assertTrue(files.size() >= 5, "vendored dijkstra genesis files: " + files);
    for (Path f : files) {
      assertNotNull(DijkstraGenesis.parse(text(f)), f.toString()); // CN131
    }
  }

  // ------------------------------------------------------------- AD133 / CN125 (Byron)

  private static String byronWith(String balance, String bvd) throws IOException {
    String base = resource("/genesis/preview-byron-genesis.json");
    String out = base;
    if (balance != null) {
      // the first non-AVVM balance value, written as the JSON token `balance`
      out =
          out.replaceFirst(
              "(\"nonAvvmBalances\"\\s*:\\s*\\{\\s*\"[^\"]+\"\\s*:\\s*)\"[0-9]+\"",
              "$1" + java.util.regex.Matcher.quoteReplacement(balance));
    }
    if (bvd != null) {
      int at = out.indexOf("\"blockVersionData\"");
      int start = out.indexOf('{', at);
      int depth = 0;
      int end = start;
      for (; end < out.length(); end++) {
        char c = out.charAt(end);
        if (c == '{') {
          depth++;
        } else if (c == '}' && --depth == 0) {
          break;
        }
      }
      out = out.substring(0, start) + bvd + out.substring(end + 1);
    }
    return out;
  }

  @Test
  void ad133_byronBalancesAreWholeNonNegativeLovelace() throws IOException {
    // (+) whole values in a number or a string still parse; the real fixture is unchanged.
    assertEquals(
        30_000_000_000_000_000L,
        ByronGenesis.parse(resource("/genesis/preview-byron-genesis.json")).totalGenesisLovelace());
    assertTrue(ByronGenesis.parse(byronWith("\"1500\"", null)).nonAvvmBalances().containsValue(1500L));
    assertTrue(ByronGenesis.parse(byronWith("1500", null)).nonAvvmBalances().containsValue(1500L));
    // (-) negative, fractional and over-max are refused.
    for (String bad : List.of("\"-1\"", "\"1.5\"", "1.5", "-1", "\"45000000000000001\"", "\"x\"")) {
      assertThrows(
          IllegalArgumentException.class, () -> ByronGenesis.parse(byronWith(bad, null)), bad);
    }
  }

  @Test
  void cn125_presentButUnreadableTxFeePolicyRefusesTheGenesis() throws IOException {
    String ok = "{\"maxTxSize\": 4096, \"txFeePolicy\": {\"summand\": \"155381000000000\", \"multiplier\": \"43946000000\"}}";
    assertNotNull(ByronGenesis.parse(byronWith(null, ok)).txRules()); // (+)
    for (String bad :
        List.of(
            "{\"maxTxSize\": 4096, \"txFeePolicy\": {\"summand\": \"-1\", \"multiplier\": \"43946000000\"}}",
            "{\"maxTxSize\": 4096, \"txFeePolicy\": {\"summand\": \"1\", \"multiplier\": \"1.5\"}}",
            "{\"maxTxSize\": 4096}",
            "{\"txFeePolicy\": {\"summand\": \"1\", \"multiplier\": \"1\"}}",
            "{\"maxTxSize\": -1, \"txFeePolicy\": {\"summand\": \"1\", \"multiplier\": \"1\"}}")) {
      assertThrows(
          IllegalArgumentException.class, () -> ByronGenesis.parse(byronWith(null, bad)), bad);
    }
  }

  // --------------------------------------------------------------------- AD134

  private static String committee(String expiry) {
    return "{ \"committee\": { \"members\": { \"keyHash-"
        + "00".repeat(28)
        + "\": "
        + expiry
        + " }, \"threshold\": 0.5 } }";
  }

  @Test
  void ad134_committeeExpiryIsAnExactNonNegativeWholeNumber() {
    assertEquals(12L, ConwayGenesis.parse(committee("12")).committeeMembers().values().iterator().next()); // (+)
    assertEquals(12L, ConwayGenesis.parse(committee("12.0")).committeeMembers().values().iterator().next());
    for (String bad : List.of("12.5", "-1", "\"x\"", "null")) {
      assertThrows(IllegalArgumentException.class, () -> ConwayGenesis.parse(committee(bad)), bad);
    }
  }

  // --------------------------------------------------------------------- AD135

  private static final RewardParams REWARD_PARAMS =
      new RewardParams(Ratio.of(3, 1000), Ratio.of(20, 100), Ratio.of(3, 10), 500);

  private static String funds(long a) {
    return "{\"initialFunds\":{\"00" + "11".repeat(28) + "22".repeat(28) + "\":" + a + "}}";
  }

  @Test
  void ad135_initialFundsAboveMaxSupplyAreRefused() {
    LedgerState ok = new LedgerState();
    GenesisStakeDistribution.seedRewards( // (+) equal gives reserves 0
        ok, ShelleyGenesisInjection.parse(funds(1000)), 1000L, REWARD_PARAMS, 0L);
    assertEquals(0L, ok.pots().orElseThrow().reserves());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            GenesisStakeDistribution.seedRewards(
                new LedgerState(),
                ShelleyGenesisInjection.parse(funds(1001)),
                1000L,
                REWARD_PARAMS,
                0L));
  }

  // --------------------------------------------------------------- AD136 / AD137

  private static String shelleyWith(String from, String to) throws IOException {
    String base = resource("/genesis/preview-shelley-genesis.json");
    assertTrue(base.contains(from), from);
    return base.replace(from, to);
  }

  @Test
  void ad137_ratiosAreBoundedAsUpstream() throws IOException {
    assertNotNull(ShelleyGenesis.parse(resource("/genesis/preview-shelley-genesis.json"))); // (+)
    for (String[] bad :
        new String[][] {
          {"\"rho\": 0.003", "\"rho\": -0.1"},
          {"\"rho\": 0.003", "\"rho\": 1.5"},
          {"\"tau\": 0.20", "\"tau\": 1.5"},
          {"\"tau\": 0.20", "\"tau\": -0.1"},
          {"\"decentralisationParam\": 1", "\"decentralisationParam\": 2"},
          {"\"activeSlotsCoeff\": 0.05", "\"activeSlotsCoeff\": 0"},
          {"\"activeSlotsCoeff\": 0.05", "\"activeSlotsCoeff\": 1.5"},
          {"\"a0\": 0.3", "\"a0\": -1"},
          {"\"rho\": 0.003", "\"rho\": {\"numerator\": 3, \"denominator\": 2}"}
        }) {
      assertThrows(
          IllegalArgumentException.class,
          () -> ShelleyGenesis.parse(shelleyWith(bad[0], bad[1])),
          bad[1]);
    }
    // (+) boundary values: a0 is unbounded above; activeSlotsCoeff may be 1; rho may be 0 or 1
    assertNotNull(ShelleyGenesis.parse(shelleyWith("\"a0\": 0.3", "\"a0\": 7")));
    assertNotNull(ShelleyGenesis.parse(shelleyWith("\"activeSlotsCoeff\": 0.05", "\"activeSlotsCoeff\": 1")));
    assertNotNull(ShelleyGenesis.parse(shelleyWith("\"rho\": 0.003", "\"rho\": 0")));
    assertNotNull(ShelleyGenesis.parse(shelleyWith("\"rho\": 0.003", "\"rho\": 1")));
  }

  // --------------------------------------------------------------------- CN131

  private static String dijkstraWith(String from, String to) throws IOException {
    String base = LiveGenesisFiles.text("dijkstra-genesis.json");
    assertTrue(base.contains(from), from);
    return base.replace(from, to);
  }

  @Test
  void cn131_leiosIntegersAreBoundedAsUpstreamTypesThem() throws IOException {
    assertNotNull(DijkstraGenesis.parse(LiveGenesisFiles.text("dijkstra-genesis.json"))); // (+)
    // boundary values accepted
    DijkstraGenesis max =
        DijkstraGenesis.parse(
            dijkstraWith("\"leiosCommitteeSize\": 900", "\"leiosCommitteeSize\": 65535")
                .replace("\"leiosVotePeriodLength\": 4000", "\"leiosVotePeriodLength\": 4294967295"));
    assertEquals(65_535L, max.leios().orElseThrow().committeeSize());
    assertEquals(4_294_967_295L, max.leios().orElseThrow().votePeriodMs());
    for (String[] bad :
        new String[][] {
          {"\"leiosCommitteeSize\": 900", "\"leiosCommitteeSize\": 65536"},
          {"\"leiosCommitteeSize\": 900", "\"leiosCommitteeSize\": 70000"},
          {"\"leiosCommitteeSize\": 900", "\"leiosCommitteeSize\": 900.5"},
          {"\"leiosCommitteeSize\": 900", "\"leiosCommitteeSize\": -1"},
          {"\"leiosVotePeriodLength\": 4000", "\"leiosVotePeriodLength\": 4294967296"},
          {"\"leiosAnnouncementPeriodLength\": 1000", "\"leiosAnnouncementPeriodLength\": 4294967296"},
          {"\"leiosDiffusionPeriodLength\": 7000", "\"leiosDiffusionPeriodLength\": 1.5"},
          {"\"maxEndorserBlockReferencesSize\": 40000", "\"maxEndorserBlockReferencesSize\": 4294967296"},
          {"\"maxEndorserBlockTxsSize\": 260000", "\"maxEndorserBlockTxsSize\": 4294967296"},
          {"\"maxRefScriptSizePerEndorserBlock\": 1048576", "\"maxRefScriptSizePerEndorserBlock\": 4294967296"}
        }) {
      assertThrows(
          IllegalArgumentException.class,
          () -> DijkstraGenesis.parse(dijkstraWith(bad[0], bad[1])),
          bad[1]);
    }
  }
}
