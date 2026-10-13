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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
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
 * P11: a pool that made no block in the rewarded epoch pays nobody, whatever the decentralisation
 * parameter {@code d} is.
 *
 * <p><b>The rule</b> (cardano-ledger {@code a8202cd7f3}, all under {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/}):
 *
 * <ul>
 *   <li>{@code Rewards.hs:351-355} — {@code mkPoolRewardInfo} looks the pool up in {@code
 *       BlocksMade} first; {@code Nothing -> Left $! StakeShare sigma}: no {@code PoolRewardInfo},
 *       and {@code mkApparentPerformance} ({@code Rewards.hs:92-95}) is never reached;
 *   <li>{@code LedgerState/PulsingReward.hs:160} — {@code blockProducingPoolInfo} keeps the {@code
 *       Right} entries only, and it is what the member pulser is given ({@code :204});
 *   <li>{@code RewardUpdate.hs:265} — {@code poolRI <- VMap.lookup poolId fvPoolRewardInfo}: a
 *       delegator of a pool that is not in that map gets no reward;
 *   <li>{@code BlockBody/Internal.hs:303-305} — {@code incrBlocks} inserts with {@code 1}, so a
 *       pool is in {@code BlocksMade} exactly when its count is at least one.
 * </ul>
 *
 * <p>Below {@code d = 4/5} the apparent performance of a zero-block pool is {@code 0}, its pot is
 * {@code 0}, and the missing block test did not show. At {@code d >= 4/5} the apparent performance
 * is {@code 1} for every pool with stake ({@code Rewards.hs:95}), so the pot of a zero-block pool
 * was its full optimal reward: only the operator credit was gated on blocks, and the delegators
 * were paid.
 *
 * <p><b>The hand-built epoch.</b> {@code maxSupply = 2 000 000}, {@code reserves = 1 000 000}, so
 * {@code totalStake = 1 000 000}, all of it delegated. {@code rho = 1/10}, {@code tau = 1/5},
 * {@code a0 = 0}, {@code nOpt = 1}, no fees. With {@code eta = 1}: {@code deltaR1 = 100 000},
 * {@code deltaT1 = 20 000}, {@code R = 80 000}, and {@code maxPool = floor(R * poolStake /
 * totalStake)} (no pledge term, no saturation). Both pools: pledge 0, cost 2 000, margin 1/10, one
 * owner with 100 000 delegated to its own pool.
 *
 * <ul>
 *   <li>IDLE: stake 400 000 (owner 100 000, member 300 000), {@code maxPool = 32 000};
 *   <li>BUSY: stake 600 000 (owner 100 000, member 500 000), {@code maxPool = 48 000}.
 * </ul>
 */
final class Regression_p11_zero_block_pool_pays_no_member_at_the_d_cap {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static final byte[] IDLE = filled(28, 0xA1);
  private static final byte[] BUSY = filled(28, 0xB2);
  private static final String IDLE_HEX = HEX.formatHex(IDLE);
  private static final String BUSY_HEX = HEX.formatHex(BUSY);

  private static final Credential IDLE_OWNER = Credential.keyHash(filled(28, 0x11));
  private static final Credential IDLE_MEMBER = Credential.keyHash(filled(28, 0x12));
  private static final Credential IDLE_REWARD = Credential.keyHash(filled(28, 0x13));
  private static final Credential BUSY_OWNER = Credential.keyHash(filled(28, 0x21));
  private static final Credential BUSY_MEMBER = Credential.keyHash(filled(28, 0x22));
  private static final Credential BUSY_REWARD = Credential.keyHash(filled(28, 0x23));

  private static final long COST = 2_000L;
  private static final Ratio MARGIN = Ratio.of(1, 10);

  /** The decentralisation values at and above the cap; {@code 4/5} itself is capped. */
  private static final List<Ratio> AT_OR_ABOVE_THE_CAP =
      List.of(Ratio.of(4, 5), Ratio.of(9, 10), Ratio.ONE);

  private static RewardsCalculator.Result compute(Ratio d, Map<String, Long> blocksByPool) {
    StakeSnapshot go =
        new StakeSnapshot(
            Map.of(
                IDLE_OWNER, 100_000L,
                IDLE_MEMBER, 300_000L,
                BUSY_OWNER, 100_000L,
                BUSY_MEMBER, 500_000L),
            Map.of(IDLE_OWNER, IDLE, IDLE_MEMBER, IDLE, BUSY_OWNER, BUSY, BUSY_MEMBER, BUSY));
    Map<String, PoolParameters> pools =
        Map.of(
            IDLE_HEX, new PoolParameters(0L, COST, MARGIN, IDLE_REWARD, List.of(IDLE_OWNER)),
            BUSY_HEX, new PoolParameters(0L, COST, MARGIN, BUSY_REWARD, List.of(BUSY_OWNER)));
    Pots pots = new Pots(0L, 1_000_000L, 0L);
    RewardParams rp = new RewardParams(Ratio.of(1, 10), Ratio.of(1, 5), Ratio.ZERO, 1L, d);
    // f = 1/20 over 200 slots: 10 expected blocks at d = 0, so ten blocks give eta = 1 there too.
    return RewardsCalculator.compute(go, pools, blocksByPool, pots, 0L, rp, 20L, 200L, 2_000_000L);
  }

  /**
   * The defect. IDLE has no {@code BlocksMade} entry, so upstream builds no {@code PoolRewardInfo}
   * for it ({@code Rewards.hs:351-355}) and its delegator's lookup fails ({@code
   * RewardUpdate.hs:265}). Only BUSY is paid, from {@code pot = floor(1 * 48 000)}:
   *
   * <ul>
   *   <li>operator {@code = 2 000 + floor((1/10 + 9/10 * 100 000/600 000) * 46 000) = 13 500};
   *   <li>member {@code = floor(9/10 * 46 000 * 500 000/600 000) = 34 500}.
   * </ul>
   *
   * <p>{@code deltaR2 = R - paid = 80 000 - 48 000 = 32 000} flows back ({@code
   * PulsingReward.hs:265}), so the reserves lose {@code 100 000 - 32 000 = 68 000}. Before the fix
   * the IDLE delegator was credited {@code floor(9/10 * 30 000 * 300 000/400 000) = 20 250} and the
   * reserves lost {@code 88 250}.
   */
  @Test
  void aPoolWithNoBlocksPaysItsDelegatorsNothingAtOrAboveTheCap() {
    for (Ratio d : AT_OR_ABOVE_THE_CAP) {
      RewardsCalculator.Result r = compute(d, Map.of(BUSY_HEX, 10L));
      assertEquals(
          Map.of(BUSY_REWARD, 13_500L, BUSY_MEMBER, 34_500L), r.rewards(), "rewards at d = " + d);
      assertEquals(Map.of(BUSY_HEX, 48_000L), r.poolRewards(), "per-pool rewards at d = " + d);
      assertEquals(20_000L, r.deltaTreasury(), "treasury inflow at d = " + d);
      assertEquals(68_000L, r.deltaReserves(), "reserves outflow at d = " + d);
    }
  }

  /**
   * A zero count is no blocks. Upstream cannot hold one ({@code incrBlocks} inserts with {@code 1},
   * {@code BlockBody/Internal.hs:303-305}); bean's operator credit already reads a stored zero as
   * "made no blocks", and the delegators follow the same test.
   */
  @Test
  void aStoredZeroBlockCountPaysItsDelegatorsNothingEither() {
    RewardsCalculator.Result r = compute(Ratio.ONE, Map.of(IDLE_HEX, 0L, BUSY_HEX, 10L));
    assertEquals(Map.of(BUSY_REWARD, 13_500L, BUSY_MEMBER, 34_500L), r.rewards());
    assertEquals(Map.of(BUSY_HEX, 48_000L), r.poolRewards());
    assertEquals(68_000L, r.deltaReserves());
  }

  /**
   * The valid neighbour: one block puts IDLE in {@code BlocksMade} ({@code Rewards.hs:358}), and at
   * {@code d >= 4/5} its apparent performance is {@code 1} whatever the count ({@code
   * Rewards.hs:95}). It is paid its whole {@code pot = 32 000}:
   *
   * <ul>
   *   <li>operator {@code = 2 000 + floor((1/10 + 9/10 * 100 000/400 000) * 30 000) = 11 750};
   *   <li>member {@code = floor(9/10 * 30 000 * 300 000/400 000) = 20 250}.
   * </ul>
   *
   * <p>All of {@code R} is paid, so nothing flows back and the reserves lose the full {@code 100
   * 000}.
   */
  @Test
  void theSamePoolIsPaidInFullOnceItHasMadeOneBlock() {
    for (Ratio d : AT_OR_ABOVE_THE_CAP) {
      RewardsCalculator.Result r = compute(d, Map.of(IDLE_HEX, 1L, BUSY_HEX, 9L));
      assertEquals(
          Map.of(
              IDLE_REWARD, 11_750L,
              IDLE_MEMBER, 20_250L,
              BUSY_REWARD, 13_500L,
              BUSY_MEMBER, 34_500L),
          r.rewards(),
          "rewards at d = " + d);
      assertEquals(
          Map.of(IDLE_HEX, 32_000L, BUSY_HEX, 48_000L),
          r.poolRewards(),
          "per-pool rewards at d = " + d);
      assertEquals(20_000L, r.deltaTreasury(), "treasury inflow at d = " + d);
      assertEquals(100_000L, r.deltaReserves(), "reserves outflow at d = " + d);
    }
  }

  /**
   * Below the cap nothing changes: the path every Praos network runs. BUSY made all ten blocks, so
   * {@code beta = 1}, {@code sigmaA = 600 000/1 000 000}, the apparent performance is {@code 5/3}
   * ({@code Rewards.hs:94}) and {@code pot = floor(5/3 * 48 000) = 80 000}:
   *
   * <ul>
   *   <li>operator {@code = 2 000 + floor(1/4 * 78 000) = 21 500};
   *   <li>member {@code = floor(3/4 * 78 000) = 58 500}.
   * </ul>
   *
   * <p>IDLE earned nothing here before the fix as well (its pot was {@code 0}).
   */
  @Test
  void belowTheCapAPoolWithNoBlocksAlreadyEarnedNothing() {
    for (Ratio d : List.of(Ratio.ZERO, Ratio.of(79, 100))) {
      RewardsCalculator.Result r = compute(d, Map.of(BUSY_HEX, 10L));
      assertEquals(
          Map.of(BUSY_REWARD, 21_500L, BUSY_MEMBER, 58_500L), r.rewards(), "rewards at d = " + d);
      assertEquals(Map.of(BUSY_HEX, 80_000L), r.poolRewards(), "per-pool rewards at d = " + d);
      assertEquals(20_000L, r.deltaTreasury(), "treasury inflow at d = " + d);
      assertEquals(100_000L, r.deltaReserves(), "reserves outflow at d = " + d);
    }
  }
}
