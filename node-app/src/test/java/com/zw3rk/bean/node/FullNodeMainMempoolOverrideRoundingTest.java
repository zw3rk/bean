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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * CN48 / CN47 (owner ruling 2026-12-06: align with cardano-node unless the divergence is an
 * explicit safety guard). CN48: an operator mempool capacity override is rounded UP to a whole
 * number of blocks like {@code Capacity.hs:73-76} (override 100000 with a one-block capacity of
 * 89088 admits to 178176). CN47: the fail-fast when {@code maxBlockBodySize <= 1024} is a config
 * safety guard and stays.
 */
final class FullNodeMainMempoolOverrideRoundingTest {

  /** Two blocks of mainnet: 2 x (90112 - 1024). */
  private static final long DEFAULT = 178_176L;

  @AfterEach
  void clear() {
    System.clearProperty(FullNodeMain.MEMPOOL_BYTES_PROP);
  }

  /** CN48 (-): the reference's own example, override 100000 over one-block 89088, gives 178176. */
  @Test
  void cn48_overrideRoundsUpToWholeBlocks() {
    assertEquals(178_176L, FullNodeMain.mempoolCapacityBytes(100_000L, () -> DEFAULT));
    assertEquals(178_176L, FullNodeMain.roundUpToWholeBlocks(100_000L, DEFAULT));
    assertEquals(89_088L, FullNodeMain.roundUpToWholeBlocks(1L, DEFAULT));
  }

  /** CN48 (+): an override that is already a whole number of blocks is unchanged. */
  @Test
  void cn48_wholeBlockOverrideIsUnchanged() {
    assertEquals(89_088L * 3, FullNodeMain.mempoolCapacityBytes(89_088L * 3, () -> DEFAULT));
    assertEquals(DEFAULT, FullNodeMain.mempoolCapacityBytes(DEFAULT, () -> DEFAULT));
  }

  /** CN48 regression: the -D form rounds too, and an unknown block size keeps the exact value. */
  @Test
  void cn48_propertyFormRoundsAndUnknownBlockSizeIsExact() {
    System.setProperty(FullNodeMain.MEMPOOL_BYTES_PROP, "100000");
    assertEquals(178_176L, FullNodeMain.mempoolCapacityBytes(0, () -> DEFAULT));
    assertEquals(
        100_000L,
        FullNodeMain.mempoolCapacityBytes(
            100_000L,
            () -> {
              throw new IllegalArgumentException("CN47: no block size in the pparams");
            }),
        "the CN47 guard throws on the default; an explicit override still boots, unrounded");
  }

  /** CN47 (WONTFIX_GUARD): a block body size at or below the overhead still fails fast. */
  @Test
  void cn47_failFastGuardIsKept() {
    assertThrows(IllegalArgumentException.class, () -> FullNodeMain.stockMempoolCapacityBytes(1_024));
    assertEquals(178_176L, FullNodeMain.stockMempoolCapacityBytes(90_112));
  }
}
