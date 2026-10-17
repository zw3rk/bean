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

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.DijkstraCertificateSlots;
import com.zw3rk.bean.ledger.conway.LeiosKeyRegistrationRule;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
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
 * A 24-key dijkstra genesis beside {@code --leios} is detected as {@link LeiosPrototype#W42} and
 * refused at boot until W42-10. {@code -Dcardano.bean.leios.w42.allowIncomplete=true} arms it.
 * {@code -Dcardano.bean.leios.prototype} only asserts: a value that contradicts the key count stops
 * the boot and leaves the process unarmed. Without {@code --leios} the sibling is not read and the
 * process stays {@link LeiosPrototype#NONE}. A 16-key sibling still arms W36.
 *
 * <p>The 24-key document is the w36 shape plus the eight keys cardano-ledger {@code 505fa722}
 * requires ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:442-468}). The fixture
 * file is still named {@code synthetic-dijkstra-genesis-w41.json}.
 *
 * <p>Runs in the boot-harness JVM: {@link BootConfigStage#resolve} arms process-wide latches.
 */
final class Lf4aW41GenesisBootHarnessTest {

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

  /** (−) {@code --leios} beside a 24-key genesis refuses to boot, and nothing is armed. */
  @Test
  void withLeiosA24KeyGenesisRefusesToBootUntilW42_10() throws Exception {
    Exception e =
        assertThrows(
            IllegalStateException.class,
            () -> BootConfigStage.resolve(args(true, "synthetic-dijkstra-genesis-w41.json")));
    assertChainMentions(e, "W42-10");
    assertSame(LeiosPrototype.NONE, LeiosPrototype.active());
    assertSame(TxLevelProjection.CONWAY, TxLevelProjection.active());
  }

  /** (+) The same 24-key genesis arms W42 when the dev/test opt-in is set. */
  @Test
  void withLeiosA24KeyGenesisArmsW42WhenTheIncompleteOptInIsSet() throws Exception {
    System.setProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42, "true");
    BootConfigStage.resolve(args(true, "synthetic-dijkstra-genesis-w41.json"));
    assertSame(LeiosPrototype.W42, LeiosPrototype.active());
    assertSame(DijkstraTxLevels.INSTANCE, TxLevelProjection.active());
  }

  /** (−) {@code --leios} with a w42 assertion beside a 16-key genesis: the boot stops. */
  @Test
  void withLeiosAContradictingAssertionStopsTheBoot() throws Exception {
    String[] args = args(true, "synthetic-dijkstra-genesis-w36.json");
    System.setProperty(LeiosPrototype.PROPERTY, "w42");
    Exception e = assertThrows(Exception.class, () -> BootConfigStage.resolve(args));
    assertChainMentions(e, "asserts W42");
    assertSame(LeiosPrototype.NONE, LeiosPrototype.active());
  }

  /** (+) Without {@code --leios} the w41 genesis is never read: the boot goes on, nothing armed. */
  @Test
  void withoutLeiosAW41GenesisIsNotRead() throws Exception {
    BootConfigStage.BootConfig cfg =
        BootConfigStage.resolve(args(false, "synthetic-dijkstra-genesis-w41.json"));
    assertSame(LeiosPrototype.NONE, LeiosPrototype.active());
    assertNull(cfg.refScriptCapSchedule(), "nothing of the dijkstra-genesis is taken");
  }

  /** (+) {@code --leios} beside a w36 genesis still arms W36. */
  @Test
  void withLeiosAW36GenesisStillArmsW36() throws Exception {
    BootConfigStage.resolve(args(true, "synthetic-dijkstra-genesis-w36.json"));
    assertSame(LeiosPrototype.W36, LeiosPrototype.active());
  }

  private static void assertChainMentions(Throwable e, String text) {
    StringBuilder chain = new StringBuilder();
    for (Throwable t = e; t != null; t = t.getCause()) {
      chain.append(t).append(" | ");
    }
    assertTrue(chain.toString().contains(text), chain.toString());
  }

  private String[] args(boolean leios, String dijkstraGenesis) throws IOException {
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
                "127.0.0.1:3001"));
    if (leios) {
      a.add("--leios");
    }
    return a.toArray(String[]::new);
  }

  private Path copy(String resource, String name) throws IOException {
    Path target = dir.resolve(name);
    try (InputStream in = Lf4aW41GenesisBootHarnessTest.class.getResourceAsStream(resource)) {
      Files.write(target, in.readAllBytes());
    }
    return target;
  }
}
