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

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.DijkstraCertificateSlots;
import com.zw3rk.bean.ledger.conway.LeiosKeyRegistrationRule;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * LF4 (w41 batch 5), the boot half: the header codec reads with the rules of the generation the
 * boot armed, and a {@code --leios-header-mode v1} that contradicts rc-2026w41 stops the boot.
 *
 * <p>Under W42 a Dijkstra header is the ledger's 12-field {@code Leios.Header} (cardano-ledger
 * {@code 505fa722} {@code libs/cardano-protocol/src/Cardano/Protocol/Leios/BlockHeader.hs:308-323},
 * {@code decodeRecordNamed "HeaderBody" (const 12)}), forged by {@code Praos2} (ouroboros-consensus
 * {@code 5cc95f4c} {@code Shelley/HFEras.hs:85}); a forge forced to 10 fields there writes a header
 * no W42 node decodes. A 24-key genesis is detected as W42 and refused at boot until W42-10, so the
 * header rules stay where they were. {@code -Dcardano.bean.leios.w42.allowIncomplete=true} arms W42
 * and installs {@code PraosHeaderCodec.Rules.W41} (the header-rule class keeps that name). A {@code
 * --leios-header-mode v1} that contradicts that shape still stops the boot before {@code arm}, so
 * {@code active()} stays {@code NONE}.
 *
 * <p>Runs in the boot-harness JVM: {@link BootConfigStage#resolve} arms process-wide latches.
 */
final class Lf4W41HeaderRulesBootHarnessTest {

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
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.UP_TO_W36);
  }

  /** (−) A w41 genesis with {@code --leios-header-mode v1}: the boot names the header mode. */
  @Test
  void aV1HeaderModeOnAW41NetworkStopsTheBoot() throws Exception {
    String[] args = args("synthetic-dijkstra-genesis-w41.json", "v1");
    Exception e = assertThrows(Exception.class, () -> BootConfigStage.resolve(args));
    assertChainMentions(e, "--leios-header-mode v1");
    assertSame(LeiosPrototype.NONE, LeiosPrototype.active(), "a refused boot arms no generation");
  }

  /** (+) A w36 genesis with {@code --leios-header-mode v1} boots, as before. */
  @Test
  void aV1HeaderModeOnAW36NetworkStillBoots() throws Exception {
    BootConfigStage.resolve(args("synthetic-dijkstra-genesis-w36.json", "v1"));
    assertSame(LeiosPrototype.W36, LeiosPrototype.active());
  }

  /** (+) The boot sets the codec's rules from the armed generation: w36 reads up to w36. */
  @Test
  void aW36BootSetsTheHeaderRulesOfW36() throws Exception {
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.W41); // what a stale latch would leave
    BootConfigStage.resolve(args("synthetic-dijkstra-genesis-w36.json", null));
    assertSame(PraosHeaderCodec.Rules.UP_TO_W36, PraosHeaderCodec.rules());
  }

  /** (−) A 24-key genesis refuses to boot and does not install the 12-field header rules. */
  @Test
  void a24KeyGenesisRefusesToBootAndLeavesTheHeaderRules() throws Exception {
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.UP_TO_W36);
    Exception e =
        assertThrows(
            IllegalStateException.class,
            () -> BootConfigStage.resolve(args("synthetic-dijkstra-genesis-w41.json", null)));
    assertChainMentions(e, "W42-10");
    assertSame(LeiosPrototype.NONE, LeiosPrototype.active());
    assertSame(PraosHeaderCodec.Rules.UP_TO_W36, PraosHeaderCodec.rules());
  }

  /** (+) The opt-in arms W42 and selects the 12-field header rules. */
  @Test
  void a24KeyGenesisArmsW42AndTheTwelveFieldHeaderRulesWhenOptedIn() throws Exception {
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.UP_TO_W36);
    System.setProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42, "true");
    BootConfigStage.resolve(args("synthetic-dijkstra-genesis-w41.json", null));
    assertSame(LeiosPrototype.W42, LeiosPrototype.active());
    assertSame(PraosHeaderCodec.Rules.W41, PraosHeaderCodec.rules());
  }

  private static void assertChainMentions(Throwable e, String text) {
    StringBuilder chain = new StringBuilder();
    for (Throwable t = e; t != null; t = t.getCause()) {
      chain.append(t).append(" | ");
    }
    assertTrue(chain.toString().contains(text), chain.toString());
  }

  private String[] args(String dijkstraGenesis, String headerMode) throws IOException {
    Path genesis = copy("/genesis/leios-164-shelley-genesis.json", "shelley-genesis.json");
    copy("/genesis/" + dijkstraGenesis, "dijkstra-genesis.json");
    List<String> a =
        new ArrayList<>(
            List.of(
                "--network",
                "leios",
                "--db-dir",
                dir.resolve("db").toString(),
                "--socket",
                dir.resolve("node.socket").toString(),
                "--shelley-genesis",
                genesis.toString(),
                "--peers",
                "127.0.0.1:3001",
                "--leios"));
    if (headerMode != null) {
      a.add("--leios-header-mode");
      a.add(headerMode);
    }
    return a.toArray(String[]::new);
  }

  private Path copy(String resource, String name) throws IOException {
    Path target = dir.resolve(name);
    try (InputStream in = Lf4W41HeaderRulesBootHarnessTest.class.getResourceAsStream(resource)) {
      Files.write(target, in.readAllBytes());
    }
    return target;
  }
}
