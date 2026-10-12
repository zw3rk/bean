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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolDelegation;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A stake pool's {@code cost} is a {@code Coin} decoded through {@code Word64}: the registration
 * may declare any value up to 2^64-1, and the POOL rule only bounds it from below ({@code sppCost
 * >= minPoolCost}, cardano-ledger {@code a8202cd7f3} Shelley/Rules/Pool.hs:252-259; decoder
 * StakePool.hs:703-704). bean keeps the raw 64 bits, so the reward split must read them unsigned,
 * as it already does for the pledge ({@code pledgeExact}, #156).
 *
 * <p>Upstream with a cost above the pot: {@code calcStakePoolOperatorReward ... | f <= cost = f}
 * and {@code calcStakePoolMemberReward ... | f <= cost = mempty} (Shelley/Rewards.hs:122-125,
 * :152-155); a pool that made no block gets no reward record (Rewards.hs:355). Read signed, a cost
 * of 2^63 was a large negative number: the pot was never "<= cost" and about 7.5e18 lovelace was
 * credited to the pool's delegators.
 */
final class Regression_cbd_uint64_pool_cost_unsigned_in_reward_split {

  private static final HexFormat HEX = HexFormat.of();
  private static final long TWO_POW_63 = Long.MIN_VALUE;
  private static final long UINT64_MAX = -1L;

  private static final BigInteger POT = BigInteger.valueOf(1_000_000_000L);
  private static final Ratio MARGIN = Ratio.of(1, 10);
  private static final long POOL_STAKE = 1_000_000_000_000L;
  private static final long OWNER_STAKE = 100_000_000_000L;
  private static final long MEMBER_STAKE = 900_000_000_000L;
  private static final long TOTAL_STAKE = 30_000_000_000_000_000L;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  // ---- the split itself
  // ---------------------------------------------------------------------------

  @Test
  void aCostOfTwoPow63PaysTheOperatorTheWholePotAndTheMemberNothing() {
    assertEquals(
        POT.longValueExact(),
        Rewards.leaderRewardExact(POT, TWO_POW_63, MARGIN, POOL_STAKE, OWNER_STAKE, TOTAL_STAKE));
    assertEquals(
        0L,
        Rewards.memberRewardExact(POT, TWO_POW_63, MARGIN, MEMBER_STAKE, POOL_STAKE, TOTAL_STAKE));
  }

  @Test
  void aCostOfUint64MaxPaysTheOperatorTheWholePotAndTheMemberNothing() {
    assertEquals(
        POT.longValueExact(),
        Rewards.leaderRewardExact(POT, UINT64_MAX, MARGIN, POOL_STAKE, OWNER_STAKE, TOTAL_STAKE));
    assertEquals(
        0L,
        Rewards.memberRewardExact(POT, UINT64_MAX, MARGIN, MEMBER_STAKE, POOL_STAKE, TOTAL_STAKE));
  }

  @Test
  void anOrdinaryCostAboveThePotBehavesTheSame() {
    long cost = 2_000_000_000L;
    assertEquals(
        POT.longValueExact(),
        Rewards.leaderRewardExact(POT, cost, MARGIN, POOL_STAKE, OWNER_STAKE, TOTAL_STAKE));
    assertEquals(
        0L, Rewards.memberRewardExact(POT, cost, MARGIN, MEMBER_STAKE, POOL_STAKE, TOTAL_STAKE));
  }

  @Test
  void anOrdinaryCostBelowThePotIsUnchanged() {
    // cost 340 ada, pot 1000 ada: operator = cost + floor((m + (1-m) s/sigma) (pot - cost)).
    long cost = 340_000_000L;
    long leader =
        Rewards.leaderRewardExact(POT, cost, MARGIN, POOL_STAKE, OWNER_STAKE, TOTAL_STAKE);
    long member =
        Rewards.memberRewardExact(POT, cost, MARGIN, MEMBER_STAKE, POOL_STAKE, TOTAL_STAKE);
    // 0.1 + 0.9 * (1e11/1e12) = 0.19 ; 0.9 * 660e6 * 0.9 = 534.6e6
    assertEquals(cost + 125_400_000L, leader);
    assertEquals(534_600_000L, member);
  }

  // ---- the real reward update
  // ---------------------------------------------------------------------

  private record Fixture(StakeSnapshot go, Map<String, PoolParameters> pools, Credential memberA) {}

  private static final byte[] POOL_A = filled(28, 0xAA);
  private static final byte[] POOL_B = filled(28, 0xBB);
  private static final Credential OWNER_A = Credential.keyHash(filled(28, 0x71));
  private static final Credential MEMBER_A = Credential.keyHash(filled(28, 0x11));
  private static final Credential REWARD_A = Credential.keyHash(filled(28, 0x91));
  private static final Credential OWNER_B = Credential.keyHash(filled(28, 0x72));
  private static final Credential MEMBER_B = Credential.keyHash(filled(28, 0x21));
  private static final Credential REWARD_B = Credential.keyHash(filled(28, 0x92));

  private static RewardsCalculator.Result compute(long costOfPoolA, Map<String, Long> blocks) {
    StakeSnapshot go =
        new StakeSnapshot(
            Map.of(
                OWNER_A, 100_000_000_000L,
                MEMBER_A, 1_000_000_000_000L,
                OWNER_B, 100_000_000_000L,
                MEMBER_B, 800_000_000_000L),
            Map.of(OWNER_A, POOL_A, MEMBER_A, POOL_A, OWNER_B, POOL_B, MEMBER_B, POOL_B));
    Map<String, PoolParameters> pools =
        Map.of(
            HEX.formatHex(POOL_A),
            new PoolParameters(0L, costOfPoolA, MARGIN, REWARD_A, List.of(OWNER_A)),
            HEX.formatHex(POOL_B),
            new PoolParameters(0L, 340_000_000L, MARGIN, REWARD_B, List.of(OWNER_B)));
    Pots pots = new Pots(0L, 10_000_000_000_000L, 1_000_000L);
    RewardParams rp = new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 500L);
    return RewardsCalculator.compute(
        go, pools, blocks, pots, pots.fees(), rp, 20L, 432_000L, 45_000_000_000_000_000L);
  }

  /** Pool A made no block; pool B made all ten. */
  private static final Map<String, Long> ONLY_B = Map.of(HEX.formatHex(POOL_B), 10L);

  /** Both pools made blocks. */
  private static final Map<String, Long> BOTH =
      Map.of(HEX.formatHex(POOL_A), 5L, HEX.formatHex(POOL_B), 5L);

  @Test
  void aPoolThatMadeNoBlockIsNotPaidWhateverItsCost() {
    // Upstream: no block, no reward record (Shelley/Rewards.hs:355).
    for (long cost : new long[] {340_000_000L, TWO_POW_63, UINT64_MAX}) {
      RewardsCalculator.Result r = compute(cost, ONLY_B);
      assertEquals(
          0L, r.rewards().getOrDefault(MEMBER_A, 0L), "cost " + Long.toUnsignedString(cost));
      assertEquals(
          0L, r.rewards().getOrDefault(REWARD_A, 0L), "cost " + Long.toUnsignedString(cost));
    }
  }

  @Test
  void theRewardUpdateTreatsAnUnsignedCostLikeAnyCostAboveThePot() {
    // A pool that made blocks with a cost far above its pot: the operator gets the whole pot and
    // the members nothing. Every cost >= the pot gives the same answer, signed-looking or not.
    RewardsCalculator.Result reference = compute(Long.MAX_VALUE, BOTH);
    assertEquals(0L, reference.rewards().getOrDefault(MEMBER_A, 0L));
    assertTrue(reference.rewards().getOrDefault(REWARD_A, 0L) > 0L, "the operator is paid the pot");
    for (long cost : new long[] {TWO_POW_63, UINT64_MAX}) {
      RewardsCalculator.Result r = compute(cost, BOTH);
      assertEquals(reference.rewards(), r.rewards(), "cost " + Long.toUnsignedString(cost));
      assertEquals(reference.deltaReserves(), r.deltaReserves());
      assertEquals(reference.deltaTreasury(), r.deltaTreasury());
    }
  }

  /**
   * The verifier's sigma-amplification probe: does a reward credited because of a signed cost enter
   * the next {@code mark} snapshot (upstream counts reward-account balances in the stake
   * distribution, State/Stake.hs:217)? Before the fix the delegator of a no-block pool with cost
   * 2^63 was credited ~7.5e18 lovelace, and that credit was frozen into the mark.
   */
  @Test
  void aPoolCostOfTwoPow63DoesNotInflateTheFrozenMarkSnapshot() {
    RewardsCalculator.Result update = compute(TWO_POW_63, ONLY_B);
    LedgerState s = new LedgerState();
    s.seedPots(new Pots(0L, 10_000_000_000_000L, 1_000_000L));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(MEMBER_A, POOL_A)),
            List.of(MEMBER_A),
            List.of(),
            List.of(),
            List.of()));
    s.seedUtxo(new Transaction.Input(filled(32, 0xA0), 0), baseAddressWithStake(MEMBER_A), 100L);
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, 300L);

    s.tickEpoch(update);

    long frozen = s.stakeSnapshots().orElseThrow().mark().stake().getOrDefault(MEMBER_A, 0L);
    assertEquals(100L, frozen, "the mark holds the UTxO stake only: no reward was credited");
    assertEquals(0L, s.rewardBalanceOf(MEMBER_A));
  }

  /** A base address (57 bytes) whose stake part is the key credential {@code c}. */
  private static byte[] baseAddressWithStake(Credential c) {
    byte[] a = new byte[57];
    Arrays.fill(a, 1, 29, (byte) 0x33);
    System.arraycopy(c.hash(), 0, a, 29, 28);
    return a;
  }
}
