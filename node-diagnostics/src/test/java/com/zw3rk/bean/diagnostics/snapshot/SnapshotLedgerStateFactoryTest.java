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
package com.zw3rk.bean.diagnostics.snapshot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

final class SnapshotLedgerStateFactoryTest {

  /** The undo-log depth (K-KPARAM); mainnet's k keeps these cases exactly as they were. */
  private static final int UNDO_DEPTH_K =
      com.zw3rk.bean.consensus.ConsensusConstants.MAINNET_SECURITY_PARAM_K;

  @Test
  void snapshotlessGenesisUsesTheSuppliedCanonicalSeedOnce() {
    int[] seedCalls = {0};
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    SnapshotLedgerStateFactory.GenesisBootstrap genesis =
        new SnapshotLedgerStateFactory.GenesisBootstrap(
            100L,
            20L,
            45_000_000L,
            state -> {
              seedCalls[0]++;
              state.seedSnapshots(empty, empty, empty, 0L);
            });

    LedgerStateTracker tracker =
        SnapshotLedgerStateFactory.build(
            null,
            null,
            "devnet",
            false,
            Optional.of(genesis),
            Optional.empty(),
            20L,
            45_000_000L,
            UNDO_DEPTH_K);

    assertNotNull(tracker);
    assertEquals(1, seedCalls[0]);
    assertEquals(0L, tracker.ledgerState().currentEpoch());
  }

  @Test
  void absentSnapshotAndGenesisRemainAStatelessRelay() {
    assertNull(
        SnapshotLedgerStateFactory.build(
            null,
            null,
            "preview",
            true,
            Optional.empty(),
            Optional.empty(),
            20L,
            45_000_000L,
            UNDO_DEPTH_K));
  }

  @Test
  void malformedGovernanceSeedFailsSoftly() {
    assertNull(
        SnapshotLedgerStateFactory.decodeGovernanceSeed(
            new byte[] {1}, new byte[] {1}, "preview", null));
  }
}
