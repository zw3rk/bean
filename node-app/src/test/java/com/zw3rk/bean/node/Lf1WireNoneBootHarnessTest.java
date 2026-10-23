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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * LF1 step 3 (gate G3), through the real boot ({@link FullNodeMain#run} to the follow seam): a node
 * without {@code --leios} opens no {@code eb-txs} store (the #193 endorser-block sidecar under the
 * database directory), and still arms its from-genesis full-validation mempool; a {@code --leios}
 * node on its default wire opens the store as before. The rule and its upstream citation are on
 * {@link Regression_lf1_wire_is_none_without_leios}.
 */
final class Lf1WireNoneBootHarnessTest {

  private static final class StopBoot extends RuntimeException {}

  private static BootProbe bootToSeam(Path dir, String... extra) throws Exception {
    Path genesis = dir.resolve("shelley-genesis.json");
    try (InputStream in =
        Lf1WireNoneBootHarnessTest.class.getResourceAsStream(
            "/genesis/leios-164-shelley-genesis.json")) {
      Files.write(genesis, in.readAllBytes());
    }
    W36LeiosSibling.writeBeside(genesis);
    String[] base = {
      "--network", "leios",
      "--db-dir", dir.toString(),
      "--socket", dir.resolve("node.socket").toString(),
      "--shelley-genesis", genesis.toString(),
      "--peers", "127.0.0.1:3001",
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
    return box[0];
  }

  /** (−) No flag, no wire given: no eb-txs store, and the mempool is still fully validated. */
  @Test
  void withoutTheFlagNoEndorserBlockStoreIsOpened(@TempDir Path dir) throws Exception {
    BootProbe probe = bootToSeam(dir);
    assertFalse(Files.exists(dir.resolve("eb-txs")), "no eb-txs store without --leios");
    assertTrue(probe.mempool().isFullValidationEnabled());
  }

  /** (+) With the flag, the default wire opens the store as before. */
  @Test
  void withTheFlagTheEndorserBlockStoreIsOpened(@TempDir Path dir) throws Exception {
    bootToSeam(dir, "--leios");
    assertTrue(Files.exists(dir.resolve("eb-txs")), "the eb-txs store on a Leios node");
  }
}
