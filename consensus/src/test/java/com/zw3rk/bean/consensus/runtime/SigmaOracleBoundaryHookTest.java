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
package com.zw3rk.bean.consensus.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.RewardsCalculator;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The soak observer must see the epoch <em>after</em> the tick. A callback placed before
 * {@code tickEpoch} would still report the pre-boundary fee pot.
 */
final class SigmaOracleBoundaryHookTest {

  @Test
  void observerSeesPostTickFeesAndEnteredEpoch() {
    byte[] poolA = filled(28, 0xAA);
    Credential delegator = Credential.keyHash(filled(28, 0x11));
    Credential rewardAcct = Credential.keyHash(filled(28, 0x99));
    LedgerState state = new LedgerState();
    StakeSnapshot go =
        new StakeSnapshot(Map.of(delegator, 1_000_000_000_000L), Map.of(delegator, poolA));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    state.seedSnapshots(empty, empty, go, 300L);
    state.seedPots(new Pots(0L, 10_000_000_000_000L, 1_000_000L));
    state.seedRewardParams(
        new RewardParams(Ratio.of(3, 1000), Ratio.of(20, 100), Ratio.of(3, 10), 500));
    state.seedPoolParams(
        Map.of(
            HexFormat.of().formatHex(poolA),
            new PoolParameters(0L, 340_000_000L, Ratio.of(0, 1), rewardAcct, List.of())));
    state.seedBlocksPrevEpoch(Map.of(HexFormat.of().formatHex(poolA), 10L));

    LedgerStateTracker tracker =
        new LedgerStateTracker(
            state, EpochSchedule.forNetwork("preview"), 20L, 86_400L, 45_000_000_000_000_000L);
    long[] seenEpoch = {-1L};
    long[] seenFees = {-1L};
    RewardsCalculator.Result[] seenUpdate = new RewardsCalculator.Result[1];
    tracker.setEpochBoundaryObserver(
        (enteredEpoch, slot, update) -> {
          seenEpoch[0] = enteredEpoch;
          seenFees[0] = state.pots().orElseThrow().fees();
          seenUpdate[0] = update;
        });

    tracker.advanceEpochTo(301L * 86_400L);

    assertEquals(301L, seenEpoch[0]);
    assertEquals(0L, seenFees[0]);
    assertNotNull(seenUpdate[0]);
    assertEquals(1_000_000L, seenUpdate[0].feesConsumed());
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
