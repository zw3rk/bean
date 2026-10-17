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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.era.Era;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * LF1 step 6, through the real boot ({@link FullNodeMain#run} to the follow seam): the boot sets
 * the process's Dijkstra-era switch from {@code --leios} before any validator or forge loop is
 * built, so the ceilings every site reads are 11 without the flag and 12 with it. The rule and its
 * upstream citation are on {@link Regression_lf1_header_ceiling_follows_the_leios_flag}
 * (cardano-node 11.0.1 {@code cardano-node/src/Cardano/Node/Protocol/Cardano.hs:183-185}).
 */
final class Lf1CeilingBootHarnessTest {

  private static final class StopBoot extends RuntimeException {}

  @AfterEach
  void restoreTheDefault() {
    Era.enableDijkstra(true);
  }

  private static void bootToSeam(Path dir, String... extra) throws Exception {
    Path genesis = dir.resolve("shelley-genesis.json");
    try (InputStream in =
        Lf1CeilingBootHarnessTest.class.getResourceAsStream(
            "/genesis/leios-164-shelley-genesis.json")) {
      Files.write(genesis, in.readAllBytes());
    }
    W36LeiosSibling.writeBeside(genesis);
    String[] base = {
      "--network",
      "leios",
      "--db-dir",
      dir.toString(),
      "--socket",
      dir.resolve("node.socket").toString(),
      "--shelley-genesis",
      genesis.toString(),
      "--leios-wire",
      "none",
      "--peers",
      "127.0.0.1:3001",
    };
    String[] args = Stream.concat(Arrays.stream(base), Arrays.stream(extra)).toArray(String[]::new);
    BootProbe[] box = new BootProbe[1];
    BootHooks hook =
        probe -> {
          box[0] = probe;
          throw new StopBoot();
        };
    assertThrows(StopBoot.class, () -> FullNodeMain.run(args, hook));
    assertNotNull(box[0]);
  }

  /** (−) A boot without --leios runs a Conway node: ceiling 11. */
  @Test
  void aBootWithoutTheFlagSetsTheConwayCeiling(@TempDir Path dir) throws Exception {
    Era.enableDijkstra(true);
    bootToSeam(dir);
    assertFalse(Era.dijkstraEnabled());
    assertEquals(11, Era.highestForgeableProtocolMajor());
  }

  /** (+) A boot with --leios runs the Dijkstra era: ceiling 12. */
  @Test
  void aBootWithTheFlagSetsTheDijkstraCeiling(@TempDir Path dir) throws Exception {
    Era.enableDijkstra(false);
    bootToSeam(dir, "--leios");
    assertTrue(Era.dijkstraEnabled());
    assertEquals(12, Era.highestForgeableProtocolMajor());
  }
}
