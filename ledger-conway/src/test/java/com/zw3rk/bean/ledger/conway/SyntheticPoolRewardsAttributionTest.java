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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Task&nbsp;#76 — the per-pool reward breakdown {@link RewardsCalculator.Result#poolRewards()}. The
 * ground truth is <b>the delegation graph, known by construction</b> (the style of {@code
 * SyntheticSigmaExactnessTest}): each pool's reward account, owners and delegators are chosen
 * disjoint, so the leader reward (→ the pool's reward account) and the member rewards (→ its
 * delegators) that the real {@link RewardsCalculator#compute} produces re-partition
 * <em>exactly</em> by pool. We drive the production reward pipeline and assert {@code poolRewards}
 * equals the hand-known split — leader + member lovelace per pool — with no oracle: it is an exact
 * re-partition of the independently-computed per-credential {@code rewards} map along that graph.
 */
final class SyntheticPoolRewardsAttributionTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final long RESERVES = 10_000_000_000_000L; // drives the monetary-expansion pot
  private static final long SLOT_COEFF_INVERSE = 20L; // f = 0.05
  private static final long EPOCH_LENGTH = 432_000L;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static final byte[] POOL_A = filled(28, 0xAA);
  private static final byte[] POOL_B = filled(28, 0xBB);
  private static final byte[] POOL_C = filled(28, 0xCC); // registered but idle (0 blocks, 0 stake)
  private static final String POOL_A_HEX = HEX.formatHex(POOL_A);
  private static final String POOL_B_HEX = HEX.formatHex(POOL_B);
  private static final String POOL_C_HEX = HEX.formatHex(POOL_C);

  // Disjoint credentials so the per-pool partition is unambiguous: a reward account and owner and
  // members that belong to exactly one pool.
  private static final Credential REWARD_A = key(0x91);
  private static final Credential REWARD_B = key(0x92);
  private static final Credential OWNER_A = key(0x71);
  private static final Credential OWNER_B = key(0x72);
  private static final Credential MEMBER_A1 = key(0x11);
  private static final Credential MEMBER_A2 = key(0x12);
  private static final Credential MEMBER_B1 = key(0x21);

  /** cost = 0, margin = 1/10, pledge = 0 (always met) ⇒ any positive pot yields leader + member. */
  private static PoolParameters pool(Credential rewardAccount, Credential owner) {
    return new PoolParameters(0L, 0L, Ratio.of(1, 10), rewardAccount, List.of(owner));
  }

  private static RewardsCalculator.Result compute() {
    // The go-snapshot stake + delegation graph, known by construction.
    Map<Credential, Long> stake =
        Map.of(
            OWNER_A,
            100_000_000_000L,
            MEMBER_A1,
            1_000_000_000_000L,
            MEMBER_A2,
            500_000_000_000L,
            OWNER_B,
            100_000_000_000L,
            MEMBER_B1,
            800_000_000_000L,
            key(0x33),
            300_000_000_000L); // a delegator to an UNREGISTERED pool — contributes nothing
    Map<Credential, byte[]> delegations =
        Map.of(
            OWNER_A,
            POOL_A,
            MEMBER_A1,
            POOL_A,
            MEMBER_A2,
            POOL_A,
            OWNER_B,
            POOL_B,
            MEMBER_B1,
            POOL_B,
            key(0x33),
            filled(28, 0xEE)); // unregistered pool
    StakeSnapshot go = new StakeSnapshot(stake, delegations);
    Map<String, PoolParameters> pools =
        Map.of(
            POOL_A_HEX, pool(REWARD_A, OWNER_A),
            POOL_B_HEX, pool(REWARD_B, OWNER_B),
            POOL_C_HEX, pool(key(0x93), key(0x73))); // idle pool: registered, no blocks, no stake
    Map<String, Long> blocks = Map.of(POOL_A_HEX, 10L, POOL_B_HEX, 5L); // C made no blocks
    Pots pots = new Pots(0L, RESERVES, 1_000_000L);
    RewardParams rp = new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 500L);
    return RewardsCalculator.compute(
        go, pools, blocks, pots, pots.fees(), rp, SLOT_COEFF_INVERSE, EPOCH_LENGTH, MAX_SUPPLY);
  }

  @Test
  void poolRewardsAreTheExactPerPoolLeaderPlusMemberSplit() {
    RewardsCalculator.Result r = compute();
    Map<String, Long> poolRewards = r.poolRewards();
    Map<Credential, Long> rewards = r.rewards();

    // Pool A's total = the leader reward credited to REWARD_A + each of A's members' rewards.
    // OWNER_A
    // is an owner ⇒ earns no member reward (its share is the leader reward, to REWARD_A), so it
    // contributes nothing here. Every credential below belongs to A alone (disjoint by
    // construction).
    long expectedA =
        rewards.getOrDefault(REWARD_A, 0L)
            + rewards.getOrDefault(MEMBER_A1, 0L)
            + rewards.getOrDefault(MEMBER_A2, 0L);
    long expectedB = rewards.getOrDefault(REWARD_B, 0L) + rewards.getOrDefault(MEMBER_B1, 0L);
    assertEquals(
        expectedA, poolRewards.getOrDefault(POOL_A_HEX, 0L), "pool A leader + member split");
    assertEquals(
        expectedB, poolRewards.getOrDefault(POOL_B_HEX, 0L), "pool B leader + member split");

    // The split is non-trivial: both pools actually earned (leader + member > 0) — proving the
    // accumulator captured real rewards, not a vacuous zero.
    assertTrue(poolRewards.get(POOL_A_HEX) > 0, "pool A earned a positive reward");
    assertTrue(poolRewards.get(POOL_B_HEX) > 0, "pool B earned a positive reward");
    assertTrue(
        rewards.get(MEMBER_A1) > 0 && rewards.get(REWARD_A) > 0, "A pays leader AND members");

    // Conservation: Σ poolRewards == Σ rewards (== effectiveRewards). Every lovelace credited is
    // attributed to exactly one pool.
    long summedPoolRewards = poolRewards.values().stream().mapToLong(Long::longValue).sum();
    assertEquals(r.effectiveRewards(), summedPoolRewards, "no reward is lost or double-attributed");
  }

  @Test
  void anIdlePoolAndUnregisteredDelegationsEarnNothing() {
    RewardsCalculator.Result r = compute();
    // Pool C is registered but made no blocks and holds no delegated stake — the leader loop gate
    // is
    // "made blocks", the member loop has no C delegators — so C is never attributed a reward.
    assertFalse(r.poolRewards().containsKey(POOL_C_HEX), "an idle pool earns no rewards");
    // The delegator to an unregistered pool (0xEE) never appears in the per-credential rewards, so
    // it cannot leak into any pool's total.
    assertFalse(
        r.rewards().containsKey(key(0x33)), "a delegation to an unregistered pool earns nothing");
    // Only the two active pools appear.
    assertEquals(2, r.poolRewards().size(), "exactly the two block-producing pools are attributed");
  }
}
