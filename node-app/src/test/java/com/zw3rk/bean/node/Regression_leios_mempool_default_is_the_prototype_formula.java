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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Mempool capacity under {@code --leios} defaults to the Leios prototype's own formula, {@code 2 ×
 * ((maxBlockBodySize − 1024) + maxEndorserBlockTxsSize)} (ouroboros-leios {@code
 * Mempool/Capacity.hs:41-93}), read from the protocol parameters. The 24 MiB floor is an explicit
 * override only. The live darwin-2 producer pins {@code -Dcardano.bean.mempool.bytes=134217728}
 * and must be unchanged by the default.
 */
final class Regression_leios_mempool_default_is_the_prototype_formula {

  private static final LongSupplier NEVER =
      () -> {
        throw new AssertionError("the stock default must not be read on a Leios wire");
      };

  @AfterEach
  void clearProperty() {
    System.clearProperty(FullNodeMain.MEMPOOL_BYTES_PROP);
  }

  private static LeiosParams magic164(long ebTx) {
    return new LeiosParams(1, 4, 7, 90_112, 100_000, ebTx, 1, 1, 3, 4);
  }

  @Test
  void liveParametersGiveTheDocumentedFigureNotTheFloor() {
    assertEquals(2_178_176L, FullNodeMain.leiosMempoolBytes(magic164(1_000_000)));
    assertTrue(FullNodeMain.leiosMempoolBytes(magic164(1_000_000)) < FullNodeMain.LEIOS_MEMPOOL_BYTES);
  }

  @Test
  void theBudgetFollowsGovernanceBothWays() {
    assertEquals(2L * (89_088 + 20_000_000), FullNodeMain.leiosMempoolBytes(magic164(20_000_000)));
    assertEquals(2L * (89_088 + 500_000), FullNodeMain.leiosMempoolBytes(magic164(500_000)));
  }

  @Test
  void aLeiosNodeDefaultsToTheFormula() {
    NodeConfig cfg =
        NodeConfig.parse(new String[] {"--network", "leios", "--leios", "--leios-wire", "demo"});
    assertEquals(2_178_176L, FullNodeMain.defaultMempoolBytes(cfg, magic164(1_000_000), NEVER));
  }

  @Test
  void theExplicitOverridesStillWinOverTheDefault() {
    long def = FullNodeMain.leiosMempoolBytes(magic164(1_000_000));
    System.setProperty(FullNodeMain.MEMPOOL_BYTES_PROP, "134217728");
    // CN48 (owner ruling 2026-12-06): an override rounds up to whole blocks (1 089 088 B each).
    assertEquals(135046912L, FullNodeMain.mempoolCapacityBytes(0, () -> def));
    System.clearProperty(FullNodeMain.MEMPOOL_BYTES_PROP);
    assertEquals(def, FullNodeMain.mempoolCapacityBytes(0, () -> def));
    assertEquals(25049024L, FullNodeMain.mempoolCapacityBytes(24_090_112L, () -> def));
  }

  /** AD14 (-): a Leios genesis whose sizes leave no room fails fast, like CN47's stock sibling. */
  @org.junit.jupiter.api.Test
  void ad14ANonPositiveBudgetFailsFastNamingTheOverride() {
    LeiosParams tiny = new LeiosParams(1, 4, 7, 1_000, 100_000, 10, 1, 1, 3, 4);
    IllegalArgumentException e =
        org.junit.jupiter.api.Assertions.assertThrows(
            IllegalArgumentException.class, () -> FullNodeMain.leiosMempoolBytes(tiny));
    assertTrue(e.getMessage().contains("--mempool-capacity-bytes"), e.getMessage());
  }

  /** AD14 (+, regression): sizeRb below the overhead is fine while the EB reservation covers it. */
  @org.junit.jupiter.api.Test
  void ad14APositiveSumStillResolves() {
    LeiosParams ok = new LeiosParams(1, 4, 7, 1_000, 100_000, 5_000, 1, 1, 3, 4);
    assertEquals(2L * ((1_000 - 1_024) + 5_000), FullNodeMain.leiosMempoolBytes(ok));
  }
}
