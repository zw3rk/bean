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

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * LF1 step 3, the mempool capacity, through the real boot ({@link FullNodeMain#run} to the follow
 * seam). Owner ruling 2026-10-14: "Make it configurable. Default to the same the stock cardano-node
 * does."
 *
 * <p><b>The upstream rule.</b> With no override, the stock node's mempool capacity is two blocks'
 * worth of transactions: {@code computeMempoolCapacity} multiplies the ledger's block capacity by
 * {@code 2} (ouroboros-consensus {@code release-ouroboros-consensus-3.0.1.0}, the version
 * cardano-node 11.0.1 builds against, {@code
 * ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Capacity.hs:59-82}), and
 * a Shelley-based block's byte capacity is {@code maxBlockBodySize − fixedBlockBodyOverhead} with
 * {@code fixedBlockBodyOverhead = 1024} ({@code
 * ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Mempool.hs:174-175,
 * 384-394}). {@code maxBlockBodySize} is the ledger's protocol parameter {@code ppMaxBBSizeL}, the
 * same field in both ledger trees. The fixture genesis says 90 112, so the stock capacity is {@code
 * 2 × (90 112 − 1024) = 178 176} bytes.
 */
final class Lf1MempoolCapacityBootHarnessTest {

  /** {@code 2 × (90 112 − 1024)}: the stock default for the fixture's maxBlockBodySize. */
  private static final long STOCK_CAPACITY_AT_90112 = 178_176L;

  private static final class StopBoot extends RuntimeException {}

  private static BootProbe bootToSeam(Path dir, String... extra) throws Exception {
    Path genesis = dir.resolve("shelley-genesis.json");
    try (InputStream in =
        Lf1MempoolCapacityBootHarnessTest.class.getResourceAsStream(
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
    assertNotNull(box[0], "the hook must observe a BootProbe before run() unwinds");
    return box[0];
  }

  /** (−) A node without --leios gets the stock node's default capacity, from the parameters. */
  @Test
  void withoutLeiosTheCapacityIsTheStockDefault(@TempDir Path dir) throws Exception {
    BootProbe probe = bootToSeam(dir);
    assertEquals(
        STOCK_CAPACITY_AT_90112,
        probe.mempool().capacityBytes(),
        "2 × (maxBlockBodySize − 1024), as the stock node computes it with no override");
  }

  /** (−) The capacity is a command-line option, and it wins over every default. */
  @Test
  void theCommandLineCapacityWins(@TempDir Path dir) throws Exception {
    BootProbe probe = bootToSeam(dir, "--mempool-capacity-bytes", "1000000");
    assertEquals(1_000_000L, probe.mempool().capacityBytes());
  }

  /**
   * (+) A --leios node on a Leios wire sizes the mempool from the 16-key sibling: {@code 2 ·
   * ((S_RB - 1024) + S_EB-tx)}, the prototype formula (commit 2a7417d38). The shelley fixture's
   * body S_RB is 90 112 and the sibling's {@code maxEndorserBlockTxsSize} S_EB-tx is 12 000 000, so
   * the budget is 2 * (89 088 + 12 000 000) = 24 178 176. The old 24 090 112 floor is no longer
   * applied; it is an explicit override only, so this value is the formula alone.
   */
  @Test
  void aLeiosNodeKeepsTheLeiosSizing(@TempDir Path dir) throws Exception {
    BootProbe probe = bootToSeam(dir, "--leios", "--leios-wire", "cip");
    assertEquals(2L * ((90_112L - 1_024L) + 12_000_000L), probe.mempool().capacityBytes());
  }

  /**
   * M3 (round-9 review): the back-pressure park budget is wired from {@code
   * -Dcardano.bean.mempool.backpressureWaitMillis} at boot; unset means no time limit.
   */
  @Test
  void theBackpressureWaitBudgetIsWiredFromTheProperty(@TempDir Path dir) throws Exception {
    System.setProperty(FullNodeMain.MEMPOOL_BACKPRESSURE_WAIT_MILLIS_PROP, "7500");
    try {
      BootProbe probe = bootToSeam(dir);
      assertEquals(
          7_500L,
          probe.mempool().backpressureWaitMillis(),
          "the park budget reaches the mempool");
    } finally {
      System.clearProperty(FullNodeMain.MEMPOOL_BACKPRESSURE_WAIT_MILLIS_PROP);
    }
  }

  @Test
  void unsetWaitBudgetMeansNoTimeLimit(@TempDir Path dir) throws Exception {
    System.clearProperty(FullNodeMain.MEMPOOL_BACKPRESSURE_WAIT_MILLIS_PROP);
    BootProbe probe = bootToSeam(dir);
    assertEquals(
        0L, probe.mempool().backpressureWaitMillis(), "default 0 = no time limit, as upstream");
  }
}
