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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * LF1 step 2, through the real boot ({@link FullNodeMain#run} to the follow seam, the {@link
 * FullNodeBootHarnessTest} recipe): a from-genesis devnet without {@code --leios} arms the
 * full-validation mempool, while a Leios node that turned its wire off keeps the relaxed one it
 * had. The rule and its upstream citation are on {@link
 * Regression_lf1_from_genesis_mempool_without_leios}: the stock node checks every mempool
 * transaction against the ledger ({@code Mempool/Impl/Common.hs:363-364} at {@code
 * release-ouroboros-consensus-3.0.1.0}).
 */
final class Lf1FromGenesisMempoolBootHarnessTest {

  private static final class StopBoot extends RuntimeException {}

  private static BootProbe bootToSeam(Path dir, String... extra) throws Exception {
    Path genesis = dir.resolve("shelley-genesis.json");
    try (InputStream in =
        Lf1FromGenesisMempoolBootHarnessTest.class.getResourceAsStream(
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
    String[] args =
        java.util.stream.Stream.concat(
                java.util.Arrays.stream(base), java.util.Arrays.stream(extra))
            .toArray(String[]::new);
    BootProbe[] box = new BootProbe[1];
    BootHooks hook =
        probe -> {
          box[0] = probe;
          throw new StopBoot();
        };
    assertThrows(StopBoot.class, () -> FullNodeMain.run(args, hook));
    assertNotNull(box[0], "the hook must observe a BootProbe before run() unwinds");
    return box[0];
  }

  /** (−) No --leios, the flag-off wire: the from-genesis mempool is fully validated. */
  @Test
  void aFromGenesisDevnetWithoutLeiosArmsFullValidation(@TempDir Path dir) throws Exception {
    BootProbe probe = bootToSeam(dir, "--leios-wire", "none");
    assertTrue(
        probe.mempool().isFullValidationEnabled(),
        "a from-genesis devnet without --leios must arm the full-validation mempool");
  }

  /** (+) A Leios node with its wire off keeps the relaxed mempool, as before the flag. */
  @Test
  void aLeiosNodeWithItsWireOffStaysRelaxed(@TempDir Path dir) throws Exception {
    BootProbe probe = bootToSeam(dir, "--leios", "--leios-wire", "none");
    assertFalse(probe.mempool().isFullValidationEnabled());
  }
}
