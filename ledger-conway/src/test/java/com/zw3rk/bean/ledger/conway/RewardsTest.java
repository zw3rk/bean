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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** The Conway reward formulas, against hand-computed values. */
final class RewardsTest {

  @Test
  void efficiencyAndIncentives() {
    assertEquals(Ratio.of(1, 2), Rewards.efficiency(100, 20, 4000)); // 100*20/4000
    // min(1, 1/2) * 3/1000 * 1_000_000 = 1500
    assertEquals(1500, Rewards.incentives(Ratio.of(1, 2), Ratio.of(3, 1000), 1_000_000));
    // efficiency > 1 is capped at 1: 1 * 3/1000 * 1_000_000 = 3000
    assertEquals(3000, Rewards.incentives(Ratio.of(2, 1), Ratio.of(3, 1000), 1_000_000));
  }

  @Test
  void efficiencyFloorsExpectedBlocksAndIsZeroWithoutBlocks() {
    // expectedBlocks = floor(epochLength / slotCoeffInverse). A non-divisible epoch floors it
    // (100 / 3 = 33) -> 10/33, matching the ledger; the old blocksMade*inv/epochLength gave 3/10.
    assertEquals(Ratio.of(10, 33), Rewards.efficiency(10, 3, 100));
    // With no blocks made, eta is 0 (not forced positive) -> no monetary-expansion contribution.
    assertEquals(Ratio.ZERO, Rewards.efficiency(0, 20, 4000));
    assertEquals(
        0, Rewards.incentives(Rewards.efficiency(0, 20, 4000), Ratio.of(3, 1000), 1_000_000));
  }

  @Test
  void treasuryTax() {
    assertEquals(200, Rewards.treasuryTax(Ratio.of(1, 5), 1000));
  }

  @Test
  void apparentPerformance() {
    // (1/10) * activeStake/poolStake = (1/10) * 1000/500 = 1/5
    assertEquals(Ratio.of(1, 5), Rewards.apparentPerformance(Ratio.of(1, 10), 1000, 500));
    assertEquals(Ratio.ZERO, Rewards.apparentPerformance(Ratio.of(1, 10), 1000, 0));
  }

  @Test
  void optimalRewardProportionalBelowSaturation() {
    // a0=0, nOpt=10 (z0=1/10), pledge=0; a pool at 1/20 relative stake (< z0) gets
    // R * relStake = 1000 * 1/20 = 50.
    assertEquals(50, Rewards.optimalReward(1000, Ratio.ZERO, 10, 0, 50, 1000));
    // a saturated pool (relStake >= z0) is capped at R * z0 = 1000 * 1/10 = 100.
    assertEquals(100, Rewards.optimalReward(1000, Ratio.ZERO, 10, 0, 1000, 1000));
  }

  @Test
  void poolPotRespectsPledge() {
    assertEquals(0, Rewards.poolPot(1000, 500, Ratio.ONE, 100), "pledge unmet => 0");
    assertEquals(100, Rewards.poolPot(500, 500, Ratio.ONE, 100), "pledge met => floor(perf*optimal)");
  }

  @Test
  void leaderReward() {
    assertEquals(100, Rewards.leaderReward(100, 200, Ratio.of(1, 10), 500, 100, 10_000), "pot <= cost");
    // pot 1000, cost 100, m=1/10, sigma=500/10000=1/20, s=100/10000=1/100
    // marginFactor = 1/10 + (9/10)*(1/100)/(1/20) = 7/25; leader = 100 + floor(7/25*900) = 352
    assertEquals(352, Rewards.leaderReward(1000, 100, Ratio.of(1, 10), 500, 100, 10_000));
  }

  @Test
  void memberReward() {
    assertEquals(0, Rewards.memberReward(100, 200, Ratio.of(1, 10), 50, 500, 10_000), "pot <= cost");
    // (9/10)*(900)*(50/10000)/(500/10000) = (9/10)*900*(1/10) = 81
    assertEquals(81, Rewards.memberReward(1000, 100, Ratio.of(1, 10), 50, 500, 10_000));
  }
}
