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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.Mempool;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * NDC fix5 (NDC-B20), through the real boot ({@link FullNodeMain#run} to the follow seam, the
 * {@link Lf1FromGenesisMempoolBootHarnessTest} recipe; a separate JVM, see {@code bootHarnessTest}
 * in {@code node-app/build.gradle.kts}). Sibling unit tests: {@link
 * Regression_ndc4_fix5_every_boot_arm_wires_the_forge_epoch}.
 */
final class Ndc4Fix5FromGenesisForgeEpochBootHarnessTest {

  private static final class StopBoot extends RuntimeException {}

  /**
   * (+) The from-genesis arm end to end ({@link FullNodeMain#run} to the follow seam, the {@link
   * Lf1FromGenesisMempoolBootHarnessTest} recipe): the booted mempool's forge state carries the
   * genesis schedule's epoch, which is {@code slot / epochLength}. Before fix5 it was {@code -1}.
   */
  @Test
  void theFromGenesisBootArmsTheForgeEpoch(@TempDir Path dir) throws Exception {
    Path genesis = dir.resolve("shelley-genesis.json");
    try (InputStream in =
        Ndc4Fix5FromGenesisForgeEpochBootHarnessTest.class.getResourceAsStream(
            "/genesis/leios-164-shelley-genesis.json")) {
      Files.write(genesis, in.readAllBytes());
    }
    String[] args = {
      "--network",
      "leios",
      "--db-dir",
      dir.toString(),
      "--socket",
      dir.resolve("node.socket").toString(),
      "--shelley-genesis",
      genesis.toString(),
      "--peers",
      "127.0.0.1:3001",
      "--leios-wire",
      "none",
    };
    BootProbe[] box = new BootProbe[1];
    BootHooks hook =
        probe -> {
          box[0] = probe;
          throw new StopBoot();
        };
    assertThrows(StopBoot.class, () -> FullNodeMain.run(args, hook));
    assertNotNull(box[0], "the hook must observe a BootProbe before run() unwinds");

    long epochLength = 21_600L;
    Mempool.ForgeValidationState state = box[0].mempool().forgeValidationState(3 * epochLength + 5);
    assertNotNull(state, "the from-genesis mempool publishes a forge state");
    assertEquals(3L, state.forgeEpoch(), "the genesis schedule's epoch of the forging slot");
  }
}
