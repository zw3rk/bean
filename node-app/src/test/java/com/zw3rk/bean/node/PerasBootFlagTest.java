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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.bench.WbBootDryRun;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Wave P0 {@code --peras} flag contracts: default OFF with zero behavioural change (the enforce
 * posture inert), {@code -Dcardano.bean.peras.cert.enforce} defaulting to true exactly when {@code
 * --peras} is active and refusing when set without it, and the fail-closed genesis gate in both
 * the real boot ({@code BootConfigStage.requirePerasGenesis}) and the workbench dry-run ({@code
 * WbBootDryRun}, mirroring {@code --leios}).
 */
final class PerasBootFlagTest {

  @BeforeEach
  void clearPerasProperty() {
    System.clearProperty(NodeConfig.PERAS_CERT_ENFORCE_PROPERTY);
  }

  @AfterEach
  void restorePerasProperty() {
    System.clearProperty(NodeConfig.PERAS_CERT_ENFORCE_PROPERTY);
  }

  @Test
  void perasDefaultsOffWithEnforceInert() {
    NodeConfig cfg = NodeConfig.parse(new String[0], Map.of());
    assertFalse(cfg.peras(), "--peras defaults OFF: zero behavioural change");
    assertFalse(cfg.perasCertEnforce(), "the enforce posture is inert while Peras is off");
  }

  @Test
  void perasOnDefaultsCertEnforceTrue() {
    NodeConfig cfg = NodeConfig.parse(new String[] {"--peras"}, Map.of());
    assertTrue(cfg.peras());
    assertTrue(
        cfg.perasCertEnforce(), "cert.enforce defaults true with --peras (the Leios posture)");
  }

  @Test
  void perasCertEnforcePropertyCanObserveOnly() {
    System.setProperty(NodeConfig.PERAS_CERT_ENFORCE_PROPERTY, "false");
    NodeConfig cfg = NodeConfig.parse(new String[] {"--peras"}, Map.of());
    assertTrue(cfg.peras());
    assertFalse(cfg.perasCertEnforce());
  }

  @Test
  void perasCertEnforcePropertyWithoutPerasRefusesTheBoot() {
    System.setProperty(NodeConfig.PERAS_CERT_ENFORCE_PROPERTY, "true");
    assertThrows(
        IllegalArgumentException.class, () -> NodeConfig.parse(new String[0], Map.of()));
  }

  @Test
  void perasCertEnforceResolutionIsStrict() {
    assertTrue(NodeConfig.resolvePerasCertEnforce(true, null));
    assertFalse(NodeConfig.resolvePerasCertEnforce(false, null));
    assertTrue(NodeConfig.resolvePerasCertEnforce(true, " TRUE "));
    assertFalse(NodeConfig.resolvePerasCertEnforce(true, "false"));
    assertThrows(IllegalArgumentException.class, () -> NodeConfig.resolvePerasCertEnforce(true, "yes"));
    assertThrows(
        IllegalArgumentException.class, () -> NodeConfig.resolvePerasCertEnforce(false, "false"));
  }

  @Test
  void bootRefusesPerasWithoutDijkstraGenesis() {
    assertThrows(
        IllegalArgumentException.class, () -> BootConfigStage.requirePerasGenesis(true, false));
    BootConfigStage.requirePerasGenesis(true, true); // present: boots
    BootConfigStage.requirePerasGenesis(false, false); // off: untouched
  }

  @Test
  void dryRunRefusesPerasWithoutDijkstraSiblingAndSuppressesArgv(@TempDir Path dir)
      throws Exception {
    Path genesisDir = writeShelleyGenesis(dir);
    WbBootDryRun.Report report =
        WbBootDryRun.dryRun(
            new WbBootDryRun.Inputs(
                genesisDir, null, List.of("127.0.0.1:3001"), 3001, dir.resolve("node.socket"),
                "devnet", false, null, null, true));
    assertTrue(
        report.errors().stream().anyMatch(e -> e.contains("--peras requires dijkstra-genesis.json")),
        "fail-closed dry-run error names the missing sibling: " + report.errors());
    assertTrue(report.argv().isEmpty(), "no argv while a fail-closed error stands");
    assertFalse(report.argvPlausible());
  }

  @Test
  void dryRunWithDijkstraSiblingEmitsPerasArgv(@TempDir Path dir) throws Exception {
    Path genesisDir = writeShelleyGenesis(dir);
    Files.writeString(genesisDir.resolve("dijkstra-genesis.json"), "{}");
    WbBootDryRun.Report report =
        WbBootDryRun.dryRun(
            new WbBootDryRun.Inputs(
                genesisDir, null, List.of("127.0.0.1:3001"), 3001, dir.resolve("node.socket"),
                "devnet", false, null, null, true));
    assertTrue(
        report.errors().stream().noneMatch(e -> e.contains("dijkstra-genesis")),
        "the sibling satisfies the gate: " + report.errors());
    assertTrue(report.argv().contains("--peras"));
  }

  @Test
  void dryRunWithoutPerasEmitsNoPerasArgv(@TempDir Path dir) throws Exception {
    Path genesisDir = writeShelleyGenesis(dir);
    WbBootDryRun.Report report =
        WbBootDryRun.dryRun(
            new WbBootDryRun.Inputs(
                genesisDir, null, List.of("127.0.0.1:3001"), 3001, dir.resolve("node.socket"),
                "devnet", false, null, null));
    assertFalse(report.argv().contains("--peras"));
    assertFalse(new WbBootDryRun.Inputs(genesisDir, null, List.of(), 1, null, "n", false, null, null)
        .peras());
  }

  private static Path writeShelleyGenesis(Path dir) throws Exception {
    String json;
    try (InputStream in =
        PerasBootFlagTest.class.getResourceAsStream("/genesis/preview-shelley-genesis.json")) {
      assertTrue(in != null, "preview shelley genesis fixture present");
      json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
    // The Preview fixture is Babbage-born (major 6), which the dry-run's birth-era check refuses
    // for a Conway/Dijkstra launcher; restate it as Conway-born (major 11) so the argv path runs.
    json = json.replaceFirst("\"major\"\\s*:\\s*6", "\"major\": 11");
    Files.writeString(dir.resolve("shelley-genesis.json"), json);
    return dir;
  }
}
