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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import com.zw3rk.bean.ledger.conway.DijkstraCertificateSlots;
import com.zw3rk.bean.ledger.conway.LeiosKeyRegistrationRule;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.node.genesis.DijkstraGenesis;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * W42-0-R1: a node without {@code --leios} is {@link LeiosPrototype#NONE}, so {@code atLeast(W36)}
 * and {@code atLeast(W42)} are false on mainnet, preview and preprod. A 16-key Leios genesis arms
 * W36. A 24-key one resolves to W42 and the boot arms it. The incomplete opt-in is ignored.
 *
 * <p>Runs in the boot-harness JVM: {@link BootConfigStage#resolve} arms process-wide latches.
 */
final class W42NonLeiosBootConfigBootHarnessTest {

  @TempDir Path dir;

  @BeforeEach
  @AfterEach
  void disarm() {
    System.clearProperty(LeiosPrototype.PROPERTY);
    System.clearProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42);
    LeiosPrototype.resetForTesting();
    TxLevelProjection.resetForTesting();
    LeiosKeyRegistrationRule.resetForTesting();
    DijkstraCertificateSlots.resetForTesting();
  }

  @Test
  void mainnetWithoutLeiosIsNonLeios() throws Exception {
    assertPublicNetworkStaysNonLeios("mainnet", 764824073L);
  }

  @Test
  void previewWithoutLeiosIsNonLeios() throws Exception {
    assertPublicNetworkStaysNonLeios("preview", 2L);
  }

  @Test
  void preprodWithoutLeiosIsNonLeios() throws Exception {
    assertPublicNetworkStaysNonLeios("preprod", 1L);
  }

  /** (+) Sixteen top-level keys, the live Musashi shape, arm W36 and not W42. */
  @Test
  void a16KeyLeiosGenesisArmsW36() throws Exception {
    String sixteen = sixteenKeyGenesis();
    assertEquals(16, topLevelKeys(sixteen));
    assertSame(LeiosPrototype.W36, DijkstraGenesis.parse(sixteen).prototype());
    assertFalse(LeiosPrototype.W36.atLeast(LeiosPrototype.W42));

    Path shelley = copyResource("/genesis/leios-164-shelley-genesis.json", "shelley-genesis.json");
    Files.writeString(dir.resolve("dijkstra-genesis.json"), sixteen);
    BootConfigStage.resolve(leiosArgs(shelley, true));

    assertSame(LeiosPrototype.W36, LeiosPrototype.active());
    assertTrue(LeiosPrototype.active().atLeast(LeiosPrototype.W36));
    assertFalse(LeiosPrototype.active().atLeast(LeiosPrototype.W42));
  }

  /**
   * (+) Twenty-four top-level keys are detected as W42 and the boot arms them. The incomplete
   * opt-in is not set. The banner names rc-2026w42.
   */
  @Test
  void a24KeyLeiosGenesisIsDetectedAsW42AndArms() throws Exception {
    String twentyFour = resource("/genesis/synthetic-dijkstra-genesis-w41.json");
    assertEquals(24, topLevelKeys(twentyFour));
    DijkstraGenesis parsed = DijkstraGenesis.parse(twentyFour);
    assertSame(LeiosPrototype.W42, parsed.prototype());
    String banner = parsed.describe(1000, 90_112);
    assertTrue(banner.startsWith("rc-2026w42"), banner);

    Path shelley = copyResource("/genesis/leios-164-shelley-genesis.json", "shelley-genesis.json");
    Files.writeString(dir.resolve("dijkstra-genesis.json"), twentyFour);
    assertFalse(LeiosPrototype.incompleteW42Allowed());
    BootConfigStage.resolve(leiosArgs(shelley, true));
    assertSame(LeiosPrototype.W42, LeiosPrototype.active());
    assertTrue(LeiosPrototype.active().atLeast(LeiosPrototype.W36));
    assertTrue(LeiosPrototype.active().atLeast(LeiosPrototype.W42));
  }

  /** (+) The dev/test opt-in arms the same 24-key genesis as W42. */
  @Test
  void a24KeyLeiosGenesisArmsW42WhenTheIncompleteOptInIsSet() throws Exception {
    String twentyFour = resource("/genesis/synthetic-dijkstra-genesis-w41.json");
    Path shelley = copyResource("/genesis/leios-164-shelley-genesis.json", "shelley-genesis.json");
    Files.writeString(dir.resolve("dijkstra-genesis.json"), twentyFour);
    System.setProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42, "true");
    BootConfigStage.resolve(leiosArgs(shelley, true));
    assertSame(LeiosPrototype.W42, LeiosPrototype.active());
    assertTrue(LeiosPrototype.active().atLeast(LeiosPrototype.W36));
    assertTrue(LeiosPrototype.active().atLeast(LeiosPrototype.W42));
  }

  private void assertPublicNetworkStaysNonLeios(String network, long magic) throws Exception {
    Path shelley = publicShelley(network);
    ShelleyGenesis parsed = ShelleyGenesis.parse(Files.readString(shelley));
    assertEquals(magic, parsed.networkMagic(), network);
    // A w36 sibling must not be read: LF2 reads dijkstra-genesis only under --leios.
    copyResource("/genesis/synthetic-dijkstra-genesis-w36.json", "dijkstra-genesis.json");

    BootConfigStage.BootConfig cfg = BootConfigStage.resolve(leiosArgs(shelley, false, network));

    assertSame(LeiosPrototype.NONE, LeiosPrototype.active(), network);
    assertFalse(LeiosPrototype.NONE.atLeast(LeiosPrototype.W36), network);
    assertFalse(LeiosPrototype.NONE.atLeast(LeiosPrototype.W42), network);
    assertFalse(LeiosPrototype.active().atLeast(LeiosPrototype.W36), network);
    assertFalse(LeiosPrototype.active().atLeast(LeiosPrototype.W42), network);
    assertNull(cfg.refScriptCapSchedule(), network + " must not take the dijkstra sibling");
    assertSame(TxLevelProjection.CONWAY, TxLevelProjection.active(), network);
  }

  /** The synthetic w36 fixture is the 16-key Musashi shape, including {@code maxPledgeLeverage}. */
  private static String sixteenKeyGenesis() throws IOException {
    String w36 = resource("/genesis/synthetic-dijkstra-genesis-w36.json");
    assertEquals(16, topLevelKeys(w36));
    assertTrue(w36.contains("\"maxPledgeLeverage\""));
    assertSame(LeiosPrototype.W36, DijkstraGenesis.parse(w36).prototype());
    return w36;
  }

  private Path publicShelley(String network) throws IOException {
    return switch (network) {
      case "preview" ->
          copyResource("/genesis/preview-shelley-genesis.json", "shelley-genesis.json");
      case "preprod" ->
          copyFile(
              find(
                  "src/integrationTest/resources/genesis/preprod-shelley-genesis.json",
                  "node-app/src/integrationTest/resources/genesis/preprod-shelley-genesis.json"),
              "shelley-genesis.json");
      case "mainnet" ->
          copyFile(
              find(
                  "../ledger-conway/src/test/resources/genesis-real/mainnet-shelley-genesis.json",
                  "ledger-conway/src/test/resources/genesis-real/mainnet-shelley-genesis.json"),
              "shelley-genesis.json");
      default -> throw new IllegalArgumentException(network);
    };
  }

  private static Path find(String... relative) {
    Path start = Path.of("").toAbsolutePath();
    for (Path dir = start; dir != null; dir = dir.getParent()) {
      for (String rel : relative) {
        Path candidate = dir.resolve(rel).normalize();
        if (Files.isRegularFile(candidate)) {
          return candidate;
        }
      }
    }
    throw new IllegalStateException("shelley genesis not found from " + start);
  }

  private String[] leiosArgs(Path shelley, boolean leios) {
    return leiosArgs(shelley, leios, "leios");
  }

  private String[] leiosArgs(Path shelley, boolean leios, String network) {
    List<String> args =
        new ArrayList<>(
            List.of(
                "--network",
                network,
                "--db-dir",
                dir.resolve("db").toString(),
                "--socket",
                dir.resolve("node.socket").toString(),
                "--shelley-genesis",
                shelley.toString(),
                "--peers",
                "127.0.0.1:3001"));
    if (leios) {
      args.add("--leios");
    }
    return args.toArray(String[]::new);
  }

  private Path copyResource(String resource, String name) throws IOException {
    Path target = dir.resolve(name);
    try (InputStream in =
        W42NonLeiosBootConfigBootHarnessTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing resource " + resource);
      }
      Files.write(target, in.readAllBytes());
    }
    return target;
  }

  private Path copyFile(Path source, String name) throws IOException {
    Path target = dir.resolve(name);
    Files.copy(source, target);
    return target;
  }

  private static String resource(String name) throws IOException {
    try (InputStream in = W42NonLeiosBootConfigBootHarnessTest.class.getResourceAsStream(name)) {
      if (in == null) {
        throw new IllegalStateException("missing resource " + name);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static int topLevelKeys(String json) {
    Object parsed = DiagnosticsJson.parse(json);
    assertTrue(parsed instanceof Map<?, ?>, "genesis must be a JSON object");
    return ((Map<?, ?>) parsed).size();
  }

  private static String chain(Throwable error) {
    StringBuilder chain = new StringBuilder();
    for (Throwable t = error; t != null; t = t.getCause()) {
      chain.append(t).append(" | ");
    }
    return chain.toString();
  }
}
