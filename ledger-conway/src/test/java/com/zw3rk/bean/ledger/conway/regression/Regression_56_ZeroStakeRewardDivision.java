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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.Rewards;
import com.zw3rk.bean.ledger.conway.RewardsCalculator;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression for issue #56: folding real mainnet history (~epoch 224) the ledger-accounting reward
 * calculation crashed with {@code ArithmeticException: rational with zero denominator} at {@code
 * Ratio.<init>} ← {@code Ratio.divide} ← {@code Rewards.leaderRewardExact} ← {@code
 * RewardsCalculator.compute} ← {@code LedgerState.computeRewardUpdate} ← {@code
 * LedgerAccountingProjection.rewardUpdate}.
 *
 * <p><b>Root cause.</b> The leader/member reward formulas divide by the pool's relative stake
 * {@code σ = poolStake/totalStake}. When a registered pool has zero delegated stake, {@code σ = 0};
 * a direct evaluation of the margin/member factor with {@code poolPot > cost} then hits {@code
 * Ratio.divide(σ)}, whose zero-numerator produces a zero <em>denominator</em> and throws (the
 * {@code totalStake == 0} sibling throws even earlier, inside {@code Ratio.of(poolStake,
 * totalStake)}). This is the same class as the already-fixed #54 ({@code totalStake ≤ 0} overflow).
 *
 * <p><b>Why the ledger never divides by zero, and why the guard is byte-exact.</b> On a well-formed
 * ledger a pool's reward pot is {@code floor(apparentPerformance · maxPool)}, and {@code
 * apparentPerformance} is {@code 0} whenever {@code poolStake == 0} (bean's {@link
 * Rewards#apparentPerformance}, mirroring cardano-ledger's {@code mkApparentPerformance} {@code
 * sigmaA == 0} guard in {@code eras/shelley/impl/src/Cardano/Ledger/Shelley/Rewards.hs}). So a
 * zero-stake pool has {@code poolPot == 0 ≤ cost} and the reward helpers return via their early
 * {@code poolPot ≤ cost} branch, never reaching the {@code σ} divide. The added {@code poolStake ==
 * 0 || totalStake ≤ 0 ⇒ 0} guards therefore only fire on inputs that are unreachable for a valid
 * state — making them a proven no-op — while turning the degenerate direct call / from-genesis
 * reserves drift into the mathematically-correct degenerate answer: a pool with no relative stake
 * earns no reward.
 */
final class Regression_56_ZeroStakeRewardDivision {

  private static final HexFormat HEX = HexFormat.of();
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L; // mainnet maxLovelaceSupply

  // Mainnet-scale reward parameters, exactly as parsed from the Shelley genesis.
  private static final Ratio RHO = Ratio.of(3, 1000);
  private static final Ratio TAU = Ratio.of(1, 5);
  private static final Ratio A0 = Ratio.of(3, 10);
  private static final long N_OPT = 500L;
  private static final long SLOT_COEFF_INVERSE = 20L; // f = 0.05
  private static final long EPOCH_LENGTH = 432_000L; // mainnet Shelley epoch length

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  // ---------------------------------------------------------------------------------------------
  // The exact #56 crash, at the two reward-helper divide sites, now returning the degenerate 0.
  // ---------------------------------------------------------------------------------------------

  /**
   * The reported stack: {@code leaderRewardExact} with a zero-stake pool ({@code σ = 0}) but a pot
   * above cost reached {@code Ratio.divide(σ)}, whose zero numerator made a zero denominator. We
   * pin that pre-fix throw on the raw {@code Ratio} operation, then assert the fixed helper returns
   * {@code 0} (no relative stake ⇒ no leader reward) instead of throwing.
   */
  @Test
  void leaderRewardZeroPoolStakeReturnsZeroInsteadOfThrowing() {
    // Reconstruct the pre-fix throw: the margin factor's `.divide(sigma)` with sigma == 0.
    Ratio sigma = Ratio.of(0L, 10_000L); // poolStake 0 ⇒ sigma == ZERO
    Ratio ownerRelative = Ratio.of(100L, 10_000L);
    assertThrows(
        ArithmeticException.class,
        () -> Ratio.ONE.subtract(Ratio.of(1, 10)).multiply(ownerRelative).divide(sigma),
        "dividing by a zero σ is the #56 crash");

    // Fixed: poolPot (1000) > cost (100) yet poolStake == 0 ⇒ leader reward is 0, not a throw.
    assertEquals(
        0L,
        Rewards.leaderRewardExact(BigInteger.valueOf(1000), 100, Ratio.of(1, 10), 0L, 0L, 10_000L));
    // The long-typed convenience overload agrees.
    assertEquals(0L, Rewards.leaderReward(1000, 100, Ratio.of(1, 10), 0L, 0L, 10_000L));
  }

  /** The sibling member-reward divide site: a member of a zero-stake pool earns 0, not a throw. */
  @Test
  void memberRewardZeroPoolStakeReturnsZeroInsteadOfThrowing() {
    assertEquals(
        0L,
        Rewards.memberRewardExact(
            BigInteger.valueOf(1000), 100, Ratio.of(1, 10), 50L, 0L, 10_000L));
    assertEquals(0L, Rewards.memberReward(1000, 100, Ratio.of(1, 10), 50L, 0L, 10_000L));
  }

  /**
   * The {@code totalStake == 0} sibling: {@code Ratio.of(poolStake, totalStake)} throws in the
   * {@code Ratio} constructor itself (zero denominator). Both reward helpers now short-circuit to
   * {@code 0} (no circulating stake to reward) rather than propagating that throw.
   */
  @Test
  void zeroTotalStakeReturnsZeroInsteadOfThrowing() {
    assertThrows(
        ArithmeticException.class,
        () -> Ratio.of(500L, 0L),
        "σ = poolStake/0 throws in the Ratio constructor");

    assertEquals(
        0L,
        Rewards.leaderRewardExact(BigInteger.valueOf(1000), 100, Ratio.of(1, 10), 500L, 100L, 0L));
    assertEquals(
        0L,
        Rewards.memberRewardExact(BigInteger.valueOf(1000), 100, Ratio.of(1, 10), 50L, 500L, 0L));
    // A negative totalStake (the #54 from-genesis reserves drift) is the same degenerate class.
    assertEquals(
        0L,
        Rewards.leaderRewardExact(BigInteger.valueOf(1000), 100, Ratio.of(1, 10), 500L, 100L, -5L));
    assertEquals(
        0L,
        Rewards.memberRewardExact(BigInteger.valueOf(1000), 100, Ratio.of(1, 10), 50L, 500L, -5L));
  }

  /**
   * Defensive guards on the pot-level divisors that a degenerate protocol parameter could zero: the
   * slot-coefficient inverse (η's expected-blocks divisor) and {@code nOpt} (saturation's {@code z0
   * = 1/nOpt}). Both are always positive on a real network, so these never bite a valid ledger, but
   * a zero would otherwise throw a zero-denominator inside {@link Rewards#efficiency}/{@link
   * Rewards#optimalRewardExact}.
   */
  @Test
  void degenerateProtocolParamsReturnZeroInsteadOfThrowing() {
    assertEquals(Ratio.ZERO, Rewards.efficiency(100, 0L, 4000)); // slotCoeffInverse == 0
    assertEquals(Ratio.ZERO, Rewards.efficiency(100, -1L, 4000)); // negative, defensive
    assertEquals(
        BigInteger.ZERO,
        Rewards.optimalRewardExact(1000, Ratio.ZERO, 0L, 0L, 500L, 1000L)); // nOpt == 0
  }

  // ---------------------------------------------------------------------------------------------
  // End-to-end: a registered zero-stake pool that produced blocks must not crash the fold.
  // ---------------------------------------------------------------------------------------------

  /**
   * A mainnet-scale epoch with a normal delegated pool <em>and</em> a registered pool that made
   * blocks but has zero delegated stake (the real-history case that surfaced #56). The fold must
   * complete, credit the zero-stake pool nothing, and still pay the normal pool.
   */
  @Test
  void computeWithZeroStakePoolThatMadeBlocksDoesNotThrow() {
    byte[] normalPool = filled(28, 0xAA);
    byte[] emptyPool = filled(28, 0xCC); // registered, produced blocks, no delegated stake
    String normalHex = HEX.formatHex(normalPool);
    String emptyHex = HEX.formatHex(emptyPool);

    Credential deleg = key(0x01);
    Credential normalRewardAcct = key(0x03);
    Credential emptyRewardAcct = key(0x04);

    Map<Credential, Long> stake = new HashMap<>();
    stake.put(deleg, 10_000_000_000_000_000L); // 10e15 delegated to the normal pool only
    Map<Credential, byte[]> delegs = new HashMap<>();
    delegs.put(deleg, normalPool);
    StakeSnapshot snap = new StakeSnapshot(stake, delegs);

    PoolParameters normalPp =
        new PoolParameters(0L, 340_000_000L, Ratio.of(1, 50), normalRewardAcct, List.of());
    PoolParameters emptyPp =
        new PoolParameters(0L, 340_000_000L, Ratio.of(1, 50), emptyRewardAcct, List.of());
    Map<String, PoolParameters> pools = Map.of(normalHex, normalPp, emptyHex, emptyPp);

    Map<String, Long> blocksByPool = new HashMap<>();
    blocksByPool.put(normalHex, 100L);
    blocksByPool.put(emptyHex, 50L); // the zero-stake pool led (produced blocks)

    RewardsCalculator.Result result =
        assertDoesNotThrow(
            () ->
                RewardsCalculator.compute(
                    snap,
                    pools,
                    blocksByPool,
                    new Pots(0L, 30_000_000_000_000_000L, 0L),
                    0L, // the frozen ssFee (sigma-7b): this fixture accrues no fees
                    new RewardParams(RHO, TAU, A0, N_OPT),
                    SLOT_COEFF_INVERSE,
                    EPOCH_LENGTH,
                    MAX_SUPPLY));

    // The zero-stake pool's operator earns nothing (its pot is 0 ⇒ leader reward floors to 0).
    assertEquals(0L, result.rewards().getOrDefault(emptyRewardAcct, 0L), "zero-stake pool ⇒ 0");
    // The normal pool still gets its leader reward — the fold is otherwise unaffected.
    assertTrue(
        result.rewards().getOrDefault(normalRewardAcct, 0L) > 0L, "normal pool still rewarded");
  }

  // ---------------------------------------------------------------------------------------------
  // Byte-exactness: the guards do not perturb any valid (non-degenerate) reward value.
  // ---------------------------------------------------------------------------------------------

  /**
   * The exact vectors asserted by {@code RewardsTest} — locked here so the #56 guards are proven a
   * byte-for-byte no-op for well-formed pools/epochs (poolStake &gt; 0, totalStake &gt; 0).
   */
  @Test
  void validRewardVectorsAreByteExact() {
    // leaderReward: pot 1000, cost 100, m=1/10, σ=500/10000, s=100/10000 ⇒ 352 (RewardsTest).
    assertEquals(352L, Rewards.leaderReward(1000, 100, Ratio.of(1, 10), 500, 100, 10_000));
    // pot ≤ cost path is unchanged: the whole pot goes to the operator.
    assertEquals(100L, Rewards.leaderReward(100, 200, Ratio.of(1, 10), 500, 100, 10_000));

    // memberReward: (9/10)*900*(50/10000)/(500/10000) = 81 (RewardsTest).
    assertEquals(81L, Rewards.memberReward(1000, 100, Ratio.of(1, 10), 50, 500, 10_000));
    assertEquals(0L, Rewards.memberReward(100, 200, Ratio.of(1, 10), 50, 500, 10_000));

    // efficiency / optimalReward for valid parameters are untouched by the defensive guards.
    assertEquals(Ratio.of(1, 2), Rewards.efficiency(100, 20, 4000));
    assertEquals(50L, Rewards.optimalReward(1000, Ratio.ZERO, 10, 0, 50, 1000));
    assertEquals(100L, Rewards.optimalReward(1000, Ratio.ZERO, 10, 0, 1000, 1000));
  }
}
