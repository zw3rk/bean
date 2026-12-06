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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.function.LongSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * LF1 step 3, the mempool capacity rule as functions (the boot is pinned by {@link
 * Lf1MempoolCapacityBootHarnessTest}).
 *
 * <p><b>The upstream rule.</b> {@code computeMempoolCapacity} with {@code
 * NoMempoolCapacityBytesOverride} is {@code 2 ×} the block capacity (ouroboros-consensus {@code
 * release-ouroboros-consensus-3.0.1.0} {@code Mempool/Capacity.hs:59-82}); a Shelley-based block's
 * byte capacity is {@code maxBlockBodySize − 1024} ({@code Shelley/Ledger/Mempool.hs:174-175,
 * 384-394}). Mainnet, PreProd and Preview run {@code maxBlockBodySize = 90 112}; mainnet's shelley
 * genesis started at 65 536.
 */
final class Regression_lf1_mempool_capacity_is_the_stock_default {

  private static final LongSupplier NEVER =
      () -> {
        throw new AssertionError("the default must not be computed when a capacity was given");
      };

  @AfterEach
  void clearProperty() {
    System.clearProperty(FullNodeMain.MEMPOOL_BYTES_PROP);
  }

  @Test
  void theStockDefaultIsTwoBlocksOfTransactionCapacity() {
    assertEquals(178_176L, FullNodeMain.stockMempoolCapacityBytes(90_112));
    assertEquals(129_024L, FullNodeMain.stockMempoolCapacityBytes(65_536));
    assertThrows(
        IllegalArgumentException.class, () -> FullNodeMain.stockMempoolCapacityBytes(1024));
  }

  @Test
  void withoutLeiosTheDefaultIsTheStockOne() {
    NodeConfig cfg = NodeConfig.parse(new String[] {"--network", "mainnet"});
    assertEquals(
        178_176L,
        FullNodeMain.defaultMempoolBytes(cfg, LeiosBootWiring.devnetLeiosParams(), () -> 90_112));
  }

  /** (+) A --leios node on a Leios wire keeps the Leios sizing and never reads the parameter. */
  @Test
  void aLeiosNodeOnALeiosWireKeepsTheLeiosSizing() {
    NodeConfig cfg =
        NodeConfig.parse(new String[] {"--network", "leios", "--leios", "--leios-wire", "demo"});
    assertEquals(
        FullNodeMain.leiosMempoolBytes(LeiosBootWiring.devnetLeiosParams()),
        FullNodeMain.defaultMempoolBytes(cfg, LeiosBootWiring.devnetLeiosParams(), NEVER));
  }

  @Test
  void theCommandLineOptionIsExactAndWins() {
    assertEquals(
        1_000_000L,
        NodeConfig.parse(new String[] {"--mempool-capacity-bytes", "1000000"})
            .mempoolCapacityBytes());
    assertEquals(0L, NodeConfig.parse(new String[] {}).mempoolCapacityBytes(), "0 = not given");
    assertThrows(
        IllegalArgumentException.class,
        () -> NodeConfig.parse(new String[] {"--mempool-capacity-bytes", "0"}));
    // CN48 (owner ruling 2026-12-06): the override is rounded up to whole blocks (89 088 B each).
    assertEquals(1069056L, FullNodeMain.mempoolCapacityBytes(1_000_000L, () -> 178_176L));
  }

  /** The older -D form keeps working, wins over the default, and must agree with the option. */
  @Test
  void theOlderPropertyKeepsWorkingAndMustAgree() {
    System.setProperty(FullNodeMain.MEMPOOL_BYTES_PROP, "2000000");
    assertEquals(2049024L, FullNodeMain.mempoolCapacityBytes(0, () -> 178_176L)); // CN48: whole blocks
    assertEquals(2049024L, FullNodeMain.mempoolCapacityBytes(2_000_000L, () -> 178_176L));
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> FullNodeMain.mempoolCapacityBytes(1_000_000L, () -> 178_176L));
    assertTrue(e.getMessage().contains("--mempool-capacity-bytes"), e.getMessage());
  }
}
