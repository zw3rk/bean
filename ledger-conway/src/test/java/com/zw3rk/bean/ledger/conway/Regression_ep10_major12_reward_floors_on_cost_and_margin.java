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

import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.filled;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * EP10 (W51 magic 164, 2026-12-20): from protocol major 12 a pool is paid on {@code max(cost,
 * ppMinPoolCost)} and {@code max(margin, ppMinPoolMargin)}, both in the operator's share and in
 * every member's (cardano-ledger {@code c632bd2ac}, {@code eras/shelley/impl/src/Cardano/Ledger/
 * Shelley/Rewards.hs:296-301} for the member, {@code :351-363} for the operator; {@code clamp = if
 * pvMajor pv >= natVersion @12 then max else const}).
 *
 * <p>bean paid every pool on its registered margin. On the W51 network ({@code minPoolMargin =
 * 0.015} in the Dijkstra genesis) pool {@code 672549f2} registered margin 0.005: bean moved about
 * 1 % of its members' share from its operator's reward account to its member, every epoch. That
 * account is not delegated, so the pool's own stake grew by the difference (+23.295454 ADA in the
 * epoch-10 {@code set} snapshot), which swapped it with the next pool in the epoch-10 Leios
 * committee (seats 15 and 16, 2.5 ADA apart). The network's first certificate of epoch 10 named
 * seat 15, and bean resolved that bit to the wrong key: the certificate failed against bean's
 * committee and bean refused the chain at block {@code 51b43db1}.
 *
 * <p>One epoch, one pool holding all the stake. {@code maxSupply = 2 000 000}, {@code reserves = 1
 * 000 000}, so {@code totalStake = 1 000 000}; {@code rho = 1/10}, {@code tau = 1/5}, {@code a0 =
 * 0}, {@code nOpt = 1}, no fees, ten blocks of ten expected: the pool's pot is 80 000. The owner
 * holds 100 000, a member 900 000; the operator's reward account is not delegated.
 */
final class Regression_ep10_major12_reward_floors_on_cost_and_margin {

  private static final byte[] POOL = filled(28, 0xB1);
  private static final String POOL_HEX = HexFormat.of().formatHex(POOL);
  private static final Credential OWNER = Credential.keyHash(filled(28, 0x21));
  private static final Credential MEMBER = Credential.keyHash(filled(28, 0x22));
  private static final Credential REWARD = Credential.keyHash(filled(28, 0x23));

  private static final RewardParams PRE_12 =
      new RewardParams(Ratio.of(1, 10), Ratio.of(1, 5), Ratio.ZERO, 1L);

  /** The W51 floors: {@code minPoolCost = 2 000}, {@code minPoolMargin = 3/200} (0.015). */
  private static final RewardParams MAJOR_12 = PRE_12.withRewardFloors(2_000L, Ratio.of(3, 200));

  private static RewardsCalculator.Result compute(long cost, Ratio margin, RewardParams rp) {
    Map<Credential, Long> stake = Map.of(OWNER, 100_000L, MEMBER, 900_000L);
    Map<Credential, byte[]> delegations = Map.of(OWNER, POOL, MEMBER, POOL);
    StakeSnapshot go = new StakeSnapshot(stake, delegations);
    Map<String, PoolParameters> pools =
        Map.of(POOL_HEX, new PoolParameters(0L, cost, margin, REWARD, List.of(OWNER)));
    return RewardsCalculator.compute(
        go, pools, Map.of(POOL_HEX, 10L), new Pots(0L, 1_000_000L, 0L), 0L, rp, 20L, 200L,
        2_000_000L);
  }

  /**
   * The defect. Margin 1/200 under a floor of 3/200: the operator is paid {@code 2 000 + floor(78
   * 000 * (3/200 + 197/200 * 1/10)) = 10 853}, the member {@code floor(78 000 * 197/200 * 9/10) =
   * 69 147}. bean paid 10 151 and 69 849, the split of the registered margin.
   */
  @Test
  void aMarginBelowTheFloorIsPaidAtTheFloor() {
    RewardsCalculator.Result r = compute(2_000L, Ratio.of(1, 200), MAJOR_12);
    assertEquals(10_853L, r.rewards().get(REWARD), "the operator's share, at margin 3/200");
    assertEquals(69_147L, r.rewards().get(MEMBER), "the member's share, at margin 3/200");
    assertFalse(r.rewards().containsKey(OWNER), "an owner earns no member reward");
    assertEquals(80_000L, r.effectiveRewards(), "the pool pays its pot, no more");
  }

  /** Cost 1 000 under a floor of 2 000: the pool is paid as if it had registered 2 000. */
  @Test
  void aCostBelowTheFloorIsPaidAtTheFloor() {
    RewardsCalculator.Result r = compute(1_000L, Ratio.of(3, 200), MAJOR_12);
    assertEquals(10_853L, r.rewards().get(REWARD), "the operator's share, at cost 2 000");
    assertEquals(69_147L, r.rewards().get(MEMBER), "the member's share, at cost 2 000");
    assertEquals(80_000L, r.effectiveRewards());
  }

  /** A margin and a cost above the floors are paid as registered. */
  @Test
  void aPoolAboveBothFloorsIsPaidAsRegistered() {
    RewardsCalculator.Result floored = compute(3_000L, Ratio.of(1, 20), MAJOR_12);
    RewardsCalculator.Result plain = compute(3_000L, Ratio.of(1, 20), PRE_12);
    assertEquals(plain.rewards(), floored.rewards());
    // 3 000 + floor(77 000 * (1/20 + 19/20 * 1/10)) = 14 165; floor(77 000 * 19/20 * 9/10) = 65 835
    assertEquals(14_165L, floored.rewards().get(REWARD));
    assertEquals(65_835L, floored.rewards().get(MEMBER));
  }

  /** Below major 12 neither floor applies ({@code clamp = const}): the registered split. */
  @Test
  void belowMajor12TheRegisteredCostAndMarginArePaid() {
    RewardsCalculator.Result margin = compute(2_000L, Ratio.of(1, 200), PRE_12);
    assertEquals(10_151L, margin.rewards().get(REWARD));
    assertEquals(69_849L, margin.rewards().get(MEMBER));
    RewardsCalculator.Result cost = compute(1_000L, Ratio.of(3, 200), PRE_12);
    // 1 000 + floor(79 000 * 0.1135) = 9 966; floor(79 000 * 0.8865) = 70 033
    assertEquals(9_966L, cost.rewards().get(REWARD));
    assertEquals(70_033L, cost.rewards().get(MEMBER));
  }

  /** A zero floor at major 12 is the registered split, as {@code max m 0 = m}. */
  @Test
  void aZeroFloorChangesNothing() {
    RewardsCalculator.Result r =
        compute(2_000L, Ratio.of(1, 200), PRE_12.withRewardFloors(0L, Ratio.ZERO));
    assertEquals(compute(2_000L, Ratio.of(1, 200), PRE_12).rewards(), r.rewards());
  }
}
