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

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.LiveRatifyInputs;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * GOV36-1 (node-app): the RATIFY monitor assembles its vote over {@link
 * FullNodeMain#spoVotingPoolStakes}-shaped pool stakes through {@link LiveRatifyInputs#assemble},
 * which preserves the snapshot minimum-1 base pool total. All-zero pool stakes with proposal
 * deposits D &gt; 0 tally over D + 1, not D. The ({@code -}) test pins the monitor-visible total;
 * the ({@code +}) test pins the deposit-free neighbour.
 */
final class Regression_gov36_1_monitor_minimum_base_pool_total {

  private static Credential key(int b) {
    byte[] hash = new byte[28];
    Arrays.fill(hash, (byte) b);
    return Credential.keyHash(hash);
  }

  private static Inputs assemble(Map<Credential, Long> poolStakes, Map<Credential, Long> deposits) {
    Map<Credential, Credential> poolOf = new LinkedHashMap<>();
    Credential pool = poolStakes.keySet().iterator().next();
    for (Credential returnAccount : deposits.keySet()) {
      poolOf.put(returnAccount, pool);
    }
    LiveRatifyInputs.PulserLedger ledger =
        new LiveRatifyInputs.PulserLedger() {
          @Override
          public Map<Credential, Long> proposalDeposits() {
            return deposits;
          }

          @Override
          public Optional<Credential> stakePoolOf(Credential account) {
            return Optional.ofNullable(poolOf.get(account));
          }

          @Override
          public Optional<Credential> rewardAccountOf(Credential p) {
            return Optional.empty();
          }
        };
    return LiveRatifyInputs.assemble(
        VoteDelegationState.EMPTY,
        c -> 0L,
        poolStakes,
        ledger,
        c -> false,
        new CommitteeState(List.of(), Ratio.ZERO, false, false),
        id -> 0L,
        0L);
  }

  @Test
  void monitorTalliesDepositsPlusOneOverZeroPoolStakes() {
    Map<Credential, Long> poolStakes = new LinkedHashMap<>();
    poolStakes.put(key(0xE1), 0L);
    long deposit = 1_000_000L;
    Inputs in = assemble(poolStakes, Map.of(key(0x11), deposit));
    assertEquals(deposit + 1L, in.totalActiveStake());
  }

  @Test
  void monitorTalliesZeroWithoutDeposits() {
    Map<Credential, Long> poolStakes = new LinkedHashMap<>();
    poolStakes.put(key(0xE1), 0L);
    Inputs in = assemble(poolStakes, Map.of());
    assertEquals(0L, in.totalActiveStake());
  }
}
