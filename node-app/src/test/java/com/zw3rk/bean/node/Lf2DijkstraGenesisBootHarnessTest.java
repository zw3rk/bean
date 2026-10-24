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

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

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
 * LF2, step 5 (gate G4 of the Leios flag): a boot without {@code --leios} reads no {@code
 * dijkstra-genesis.json}, so nothing of the Dijkstra era is armed from it. The one thing it still
 * armed was the reference-script cap schedule (update keys 34 and 35), which a from-genesis mempool
 * and the forge's per-block budget follow.
 *
 * <p>The rule: Conway has no such parameters. Its caps are constants, {@code
 * ppMaxRefScriptSizePerTxG = const (200 * 1024)} and {@code ppMaxRefScriptSizePerBlockG = const
 * (1024 * 1024)} (cardano-ledger {@code a8202cd7f3} {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:982-983}; {@code
 * cardano-ledger-conway-1.22.1.0} {@code :980-981}); only Dijkstra makes them parameters ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:192-195} at the pin, {@code :151-154}
 * at 1.22.1.0). A node without {@code --leios} is a Conway node: the stock node runs Dijkstra only
 * under {@code ExperimentalHardForksEnabled} (cardano-node 11.0.1 {@code
 * cardano-node/src/Cardano/Node/Protocol/Cardano.hs:183-185}).
 *
 * <p>Runs in the boot-harness JVM: {@link BootConfigStage#resolve} arms process-wide latches.
 */
final class Lf2DijkstraGenesisBootHarnessTest {

  @TempDir Path dir;

  @BeforeEach
  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
    TxLevelProjection.resetForTesting();
    LeiosKeyRegistrationRule.resetForTesting();
    DijkstraCertificateSlots.resetForTesting();
  }

  /**
   * (−) Without {@code --leios}, beside a dijkstra-genesis: no reference-script cap schedule, so
   * the caps are Conway's constants.
   */
  @Test
  void withoutLeiosTheReferenceScriptCapsAreConwaysAndNoDijkstraGenesisIsRead() throws Exception {
    assertNull(
        BootConfigStage.resolve(args(false)).refScriptCapSchedule(),
        "a node without --leios must not take its reference-script caps from a dijkstra-genesis");
  }

  /** (+) With {@code --leios} the schedule starts from the dijkstra-genesis, as before. */
  @Test
  void withLeiosTheReferenceScriptCapsStartFromTheDijkstraGenesis() throws Exception {
    assertNotNull(BootConfigStage.resolve(args(true)).refScriptCapSchedule());
  }

  private String[] args(boolean leios) throws IOException {
    Path genesis = copy("/genesis/leios-164-shelley-genesis.json", "shelley-genesis.json");
    copy("/genesis/synthetic-dijkstra-genesis-w41.json", "dijkstra-genesis.json");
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
    try (InputStream in = Lf2DijkstraGenesisBootHarnessTest.class.getResourceAsStream(resource)) {
      Files.write(target, in.readAllBytes());
    }
    return target;
  }
}
