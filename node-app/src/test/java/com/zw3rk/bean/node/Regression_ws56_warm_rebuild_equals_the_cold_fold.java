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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.CollateralFeeStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * WS56 (WS52 H1) — a from-genesis node's WARM restart must reach exactly the state a COLD
 * from-genesis fold with the recurring RATIFY monitor reaches.
 *
 * <p>A cold boot (empty chain store) folds every block through the live composite: governance
 * (after the monitor's pre-block capture), σ, then the monitor, which answers σ's deposit returns,
 * prunes governance and the committee hot keys, adopts committee changes, advances the protocol
 * parameters and hands the enacted major to both DRep indexes. A warm boot used to rebuild σ ALONE
 * from the chain store ({@code FromGenesisCertStateReplay}), before the monitor existed, and
 * started governance, the committee, the parameters and the monitor at genesis. σ then depended on
 * whether the node had been restarted — and σ drives leadership, header checks and Leios vote
 * seats. Before the fix every restart point below differed: governance and the hot keys from the
 * first block, then σ, σ's DRep major, the relation, the freeze, the parameters, the delivered
 * updates and the committee once a boundary had enacted.
 *
 * <p>The chain and what is compared are described on {@link Ws56GenesisChainFixtures}. These cases
 * date the boot from {@code LedgerPoint.GENESIS}; the production-shaped boot (a {@code null} base
 * point) arms the same monitor once the from-genesis RATIFY seed is re-enabled.
 */
final class Regression_ws56_warm_rebuild_equals_the_cold_fold {

  /**
   * (+) A restart after any block — mid-epoch, on a boundary, before and after each enactment —
   * rebuilds the state the cold fold held at that block, and following on from there reaches the
   * cold fold's state after every later block. {@code stored} is how many blocks the chain store
   * holds at the restart; 11 is a restart at the tip.
   */
  @ParameterizedTest(name = "restart with {0} block(s) stored")
  @ValueSource(ints = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11})
  void aWarmRestartReachesTheColdFoldsState(int stored, @TempDir Path dir) {
    CollateralFeeStore fees = CollateralFeeStore.inMemory();
    fees.markCompleteFromGenesis(); // the live UTxO sink recorded every block (none forfeits)
    Ws56GenesisChainFixtures.assertWarmRestartMatchesTheColdFold(
        stored, dir, LedgerPoint.GENESIS, fees, null);
  }

  /**
   * (+) A node whose collateral-fee record predates its chain takes WS44's one-time backfill walk
   * instead; that walk folds governance and the monitor too, so it reaches the same state.
   */
  @ParameterizedTest(name = "backfill with {0} block(s) stored")
  @ValueSource(ints = {5, 11})
  void theOneTimeCollateralBackfillWalkReachesTheColdFoldsStateToo(int stored, @TempDir Path dir)
      throws Exception {
    CollateralFeeStore fees = CollateralFeeStore.inMemory(); // not complete: the backfill runs
    try (RawUtxoStore genesis =
        RawUtxoStore.build(
            dir.resolve("genesis-base"),
            List.of(new RawUtxoStore.Entry(new byte[32], 0, genesisOutput())).iterator())) {
      Ws56GenesisChainFixtures.assertWarmRestartMatchesTheColdFold(
          stored, dir, LedgerPoint.GENESIS, fees, genesis);
    }
    assertTrue(fees.completeFromGenesis(), "the backfill completed the record");
    assertFalse(Files.exists(dir.resolve("warm-scratch")), "and removed its scratch UTxO");
  }

  /** The fixture is not vacuous (see {@link Ws56GenesisChainFixtures#assertTheColdFoldEnacts}). */
  @Test
  void theColdFoldEnactsReturnsDepositsAndReplacesTheCommittee(@TempDir Path dir) {
    Ws56GenesisChainFixtures.assertTheColdFoldEnacts(dir, LedgerPoint.GENESIS);
  }

  /**
   * An enterprise output of 5 ADA: the genesis UTxO base the backfill's scratch UTxO starts from.
   */
  private static byte[] genesisOutput() {
    byte[] address = new byte[29];
    address[0] = 0x60;
    java.util.Arrays.fill(address, 1, 29, (byte) 0x21);
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(5_000_000L)
        .toByteArray();
  }
}
