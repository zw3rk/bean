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
 * LF4a (w41 batch 1): a node whose network declares rc-2026w41 stops at boot with "recognised, not
 * yet supported", whether the generation comes from the {@code dijkstra-genesis.json} beside the
 * shelley genesis or from the {@code -Dcardano.bean.leios.prototype} override, so no node runs the
 * w36 wire and rules on a w41 network (the delta's batches 2-8 are not implemented yet; batch 9
 * lifts the refusal).
 *
 * <p>The w41 genesis is the w36 document plus the eight keys cardano-ledger {@code 505fa722}
 * requires ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:442-468}); the w40a
 * line ({@code d93c6546} {@code :361-379}) and bean's pin {@code a8202cd7f3} ({@code :361-379})
 * have none of them. The Leios flag gates all of it (LF2 gate G4): without {@code --leios} no
 * dijkstra-genesis is read, nothing is armed, and the same w41 file stops nothing.
 *
 * <p>Runs in the boot-harness JVM: {@link BootConfigStage#resolve} arms process-wide latches.
 */
final class Lf4aW41GenesisBootHarnessTest {

  @TempDir Path dir;

  @BeforeEach
  @AfterEach
  void disarm() {
    System.clearProperty(LeiosPrototype.PROPERTY);
    LeiosPrototype.resetForTesting();
    TxLevelProjection.resetForTesting();
    LeiosKeyRegistrationRule.resetForTesting();
    DijkstraCertificateSlots.resetForTesting();
  }

  /** (−) {@code --leios} beside a w41 genesis: the boot stops, and nothing is armed. */
  @Test
  void withLeiosAW41GenesisStopsTheBoot() throws Exception {
    String[] args = args(true, "synthetic-dijkstra-genesis-w41.json");
    Exception e = assertThrows(Exception.class, () -> BootConfigStage.resolve(args));
    assertRecognisedNotYetSupported(e);
    assertSame(LeiosPrototype.NONE, LeiosPrototype.active(), "a refused boot arms no generation");
    assertSame(TxLevelProjection.CONWAY, TxLevelProjection.active());
  }

  /** (−) {@code --leios} with a w41 override beside a w36 genesis: the boot stops too. */
  @Test
  void withLeiosAW41OverrideStopsTheBoot() throws Exception {
    String[] args = args(true, "synthetic-dijkstra-genesis-w36.json");
    System.setProperty(LeiosPrototype.PROPERTY, "w41");
    Exception e = assertThrows(Exception.class, () -> BootConfigStage.resolve(args));
    assertRecognisedNotYetSupported(e);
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

  private static void assertRecognisedNotYetSupported(Throwable e) {
    StringBuilder chain = new StringBuilder();
    for (Throwable t = e; t != null; t = t.getCause()) {
      chain.append(t).append(" | ");
    }
    assertTrue(chain.toString().contains("recognised, not yet supported"), chain.toString());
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
