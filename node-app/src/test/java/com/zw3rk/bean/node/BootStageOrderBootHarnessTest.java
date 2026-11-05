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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ARCH-GOD: the boot of {@link FullNodeMain#run} is split into named stages. This boots the real
 * node to the follow seam and pins the stage order through {@link BootHooks#onStage}, and the
 * process-wide state the later stages depend on at the boundary where they begin.
 *
 * <p>Runs in the boot-harness JVM (the {@code *BootHarnessTest} name): booting arms process-global
 * latches that a later unit test in a shared JVM could not re-arm.
 */
final class BootStageOrderBootHarnessTest {

  /** Thrown from the hook at the follow seam to unwind the boot before any peer is dialed. */
  private static final class StopBoot extends RuntimeException {}

  @Test
  void theStagesRunInBootOrderWithTheLevelProjectionArmedBeforeTheLedgerStage(@TempDir Path dir)
      throws Exception {
    Path genesis = dir.resolve("shelley-genesis.json");
    try (InputStream in =
        BootStageOrderBootHarnessTest.class.getResourceAsStream(
            "/genesis/leios-164-shelley-genesis.json")) {
      Files.write(genesis, in.readAllBytes());
    }
    W36LeiosSibling.writeBeside(genesis);
    String[] args = {
      "--network",
      "leios",
      "--db-dir",
      dir.toString(),
      "--socket",
      dir.resolve("node.socket").toString(),
      "--shelley-genesis",
      genesis.toString(),
      // LF2: the Dijkstra level projection is armed only in a process that runs the Dijkstra era.
      "--leios",
      "--leios-wire",
      "none",
      "--peers",
      "127.0.0.1:3001",
    };
    List<String> stages = new ArrayList<>();
    TxLevelProjection[] atLedgerStage = new TxLevelProjection[1];
    BootHooks hooks =
        new BootHooks() {
          @Override
          public void onStage(String stage) {
            stages.add(stage);
            if (stage.equals("serve")) {
              assertTrue(
                  FullNodeMain.locliInstallAttemptedBeforeServers,
                  "the locli install is attempted before the servers start");
            }
            if (stage.equals("ledger-state")) {
              atLedgerStage[0] = TxLevelProjection.active();
            }
          }

          @Override
          public void onWired(BootProbe probe) {
            stages.add("wired");
            throw new StopBoot();
          }
        };

    assertThrows(StopBoot.class, () -> FullNodeMain.run(args, hooks));

    assertEquals(
        List.of(
            "config",
            "storage",
            "local-services",
            "serve",
            "ledger-state",
            "peer-selection",
            "validation",
            "fold-sinks",
            "follow-sinks",
            "production",
            "finish",
            "wired"),
        stages,
        "the boot stages, in boot order");
    assertSame(
        DijkstraTxLevels.INSTANCE,
        atLedgerStage[0],
        "the Dijkstra level projection is armed before the ledger-state stage builds the first"
            + " fold site");
  }
}
