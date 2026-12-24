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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.DijkstraCertificateSlots;
import com.zw3rk.bean.ledger.conway.LeiosKeyRegistrationRule;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * cardano-node 12.0.0 (#6821/#6822): a stock flagless Bean node ({@code --leios} off) on a network
 * whose dijkstra-genesis declares the released generation loads that genesis and arms the {@code
 * V12_0}-compatible Dijkstra era rules — {@code PraosHeaderCodec.Rules.W49} header hashing/
 * decoding, the Dijkstra transaction-level projection, BLS PoP verification, the ref-script cap
 * schedule — while {@code --leios} keeps gating the prototype lines, N2N V17 and Leios production.
 * Live Musashi 11.3 ({@code --leios} + magic 164) still arms {@code W51A} unchanged.
 */
final class Node12FlaglessV12BootHarnessTest {

  @TempDir Path dir;

  @BeforeEach
  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
    TxLevelProjection.resetForTesting();
    LeiosKeyRegistrationRule.resetForTesting();
    DijkstraCertificateSlots.resetForTesting();
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.UP_TO_W36);
    HandshakeClient.useMaxNegotiableVersion(HandshakeClient.MAX_VERSION);
  }

  @Test
  @DisplayName(
      "(+) flagless on a released (W49-keyed) dijkstra-genesis: V12_0 rules armed, N2N stays V16")
  void flaglessBootOnReleasedGenesisArmsV12_0() throws Exception {
    BootConfigStage.BootConfig cfg =
        BootConfigStage.resolve(args("/genesis/preview-shelley-genesis.json", false, false));

    assertSame(LeiosPrototype.V12_0, LeiosPrototype.active(), "the released generation is armed");
    assertSame(
        PraosHeaderCodec.Rules.W49,
        PraosHeaderCodec.rules(),
        "PV12 headers hash body+signature and decode as Leios.Header");
    assertSame(DijkstraTxLevels.INSTANCE, TxLevelProjection.active());
    assertNotNull(
        cfg.refScriptCapSchedule(), "the genesis ref-script caps are seeded flaglessly (#6821)");
    assertNotNull(
        DijkstraCertificateSlots.installed(), "the BLS PoP verifier is installed flaglessly");
    assertEquals(
        HandshakeClient.MAX_VERSION,
        HandshakeClient.maxNegotiableVersion(),
        "N2N V17 stays gated on --leios");
    assertTrue(
        LeiosPrototype.active().selectsLeiosCommitteeFromPoolDistr(),
        "the committee follows the released PoolDistr rule");
  }

  @Test
  @DisplayName("(+) --leios on live Musashi (magic 164) still arms W51A unchanged")
  void leiosMusashiStillArmsW51A() throws Exception {
    BootConfigStage.resolve(args("/genesis/leios-164-shelley-genesis.json", true, false));
    assertSame(LeiosPrototype.W51A, LeiosPrototype.active());
    assertTrue(
        !LeiosPrototype.active().selectsLeiosCommitteeFromPoolDistr(),
        "11.3 keeps the pre-#6381 candidate set");
  }

  @Test
  @DisplayName("(+) --protocol-major 12 is accepted without --leios; above the ceiling is not")
  void protocolMajor12AcceptedFlaglessly() throws Exception {
    NodeConfig cfg = NodeConfig.parse(args("/genesis/preview-shelley-genesis.json", false, true));
    assertEquals(12, cfg.producerProtocolMajor());
    assertTrue(!cfg.leios());

    String[] thirteen = args("/genesis/preview-shelley-genesis.json", false, true);
    thirteen[thirteen.length - 1] = "13";
    IllegalArgumentException refused =
        assertThrows(IllegalArgumentException.class, () -> NodeConfig.parse(thirteen));
    assertTrue(
        refused.getMessage().contains("--protocol-major 13"), refused.getMessage());
  }

  @Test
  @DisplayName("(-) flagless beside a retired w36 genesis still arms nothing (LF2 posture kept)")
  void flaglessBesideRetiredGenesisStaysNone() throws Exception {
    Path shelley = copy("/genesis/preview-shelley-genesis.json", "shelley-genesis.json");
    copy("/genesis/synthetic-dijkstra-genesis-w36.json", "dijkstra-genesis.json");
    BootConfigStage.BootConfig cfg =
        BootConfigStage.resolve(flaglessArgs(shelley, "preview").toArray(String[]::new));

    assertSame(LeiosPrototype.NONE, LeiosPrototype.active());
    assertNull(cfg.refScriptCapSchedule(), "no schedule is taken from a retired document");
    assertSame(TxLevelProjection.CONWAY, TxLevelProjection.active());
    assertSame(PraosHeaderCodec.Rules.UP_TO_W36, PraosHeaderCodec.rules());
  }

  private String[] args(String shelleyResource, boolean leios, boolean protocolMajor12)
      throws IOException {
    Path shelley = copy(shelleyResource, "shelley-genesis.json");
    copy("/genesis/mainnet-dijkstra-genesis.json", "dijkstra-genesis.json");
    String network = leios ? "leios" : "preview";
    List<String> a = new ArrayList<>(flaglessArgs(shelley, network));
    if (leios) {
      a.add("--leios");
    }
    if (protocolMajor12) {
      a.add("--protocol-major");
      a.add("12");
    }
    return a.toArray(String[]::new);
  }

  private List<String> flaglessArgs(Path shelley, String network) {
    return List.of(
        "--network",
        network,
        "--db-dir",
        dir.resolve("db").toString(),
        "--socket",
        dir.resolve("node.socket").toString(),
        "--shelley-genesis",
        shelley.toString(),
        "--peers",
        "127.0.0.1:3001");
  }

  private Path copy(String resource, String name) throws IOException {
    Path target = dir.resolve(name);
    try (InputStream in = Node12FlaglessV12BootHarnessTest.class.getResourceAsStream(resource)) {
      assertNotNull(in, "missing test resource " + resource);
      Files.write(target, in.readAllBytes());
    }
    return target;
  }
}
