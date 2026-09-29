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

import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.CollateralFeeStore;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * WS56 — a <b>production-shaped</b> from-genesis boot (a {@code null} base point, which is what
 * {@code SnapshotBundleLoader} hands every snapshot-less boot) arms the recurring RATIFY monitor
 * again, and its warm restarts equal its cold fold.
 *
 * <p>This replaces {@code Regression_ws52_no_genesis_ratify_monitor}, which pinned the owner
 * decision of 2026-09-29 (WS52 H1, "revert now, fix properly"): no monitor from genesis until the
 * σ-only warm rebuild could no longer make σ depend on restart history. WS56 made the rebuild fold
 * governance, σ and the monitor together ({@link
 * Regression_ws56_warm_rebuild_equals_the_cold_fold}), so the from-genesis arm of {@code
 * GovernanceBoot.buildRatifySeed} dates itself from {@code FullNodeMain.GENESIS_POINT} again (WS42
 * / WS38 M2): upstream installs governance at the Conway translation from the Conway genesis
 * (cardano-ledger {@code a8202cd7f3} {@code Conway/Translation.hs:71-83}), and a from-genesis fold
 * has no earlier instant than the chain's origin.
 *
 * <p>The chain and what is compared are described on {@link Ws56GenesisChainFixtures}.
 */
final class Regression_ws56_from_genesis_boot_arms_the_ratify_monitor {

  /** (+) The null base point yields the conway-genesis seed, dated from genesis. */
  @Test
  void aNullBasePointBootArmsTheMonitorFromTheConwayGenesis(@TempDir Path dir) {
    try (ChainDb empty = Ws56GenesisChainFixtures.chain(dir.resolve("empty"), 0)) {
      Ws56GenesisChainFixtures.Node node =
          Ws56GenesisChainFixtures.boot(
              empty, CollateralFeeStore.inMemory(), null, dir.resolve("scratch"), null);
      GovernanceBoot.RatifySeed seed = node.wiring().ratifySeed();
      assertNotNull(seed, "a null base point must not blank the from-genesis RATIFY seed");
      assertEquals("conway-genesis", seed.origin());
      assertEquals(0L, seed.bootstrapEpoch(), "dated from GENESIS_POINT: epoch 0");
    }
  }

  /** (+) The cold fold of the production-shaped boot enacts, returns and replaces as expected. */
  @Test
  void theColdFoldEnactsReturnsDepositsAndReplacesTheCommittee(@TempDir Path dir) {
    Ws56GenesisChainFixtures.assertTheColdFoldEnacts(dir, null);
  }

  /**
   * (+) Its warm restart after any block equals its cold fold, there and after every later block.
   */
  @ParameterizedTest(name = "restart with {0} block(s) stored")
  @ValueSource(ints = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11})
  void aWarmRestartReachesTheColdFoldsState(int stored, @TempDir Path dir) {
    CollateralFeeStore fees = CollateralFeeStore.inMemory();
    fees.markCompleteFromGenesis();
    Ws56GenesisChainFixtures.assertWarmRestartMatchesTheColdFold(stored, dir, null, fees, null);
  }
}
