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
 * Regression for issue #54: the mainnet ledger-accounting fold crashed deterministically with
 * {@code ArithmeticException: BigInteger out of long range} at the first Shelley reward epoch,
 * propagating {@code RewardsCalculator.compute → Ratio.floorToLong} up through {@code
 * LedgerAccountingProjection.apply}.
 *
 * <p><b>Root cause.</b> The reward formula divides by {@code totalStake = maxLovelaceSupply −
 * reserves}. On a well-formed ledger {@code reserves < maxLovelaceSupply}, so {@code totalStake >
 * 0} and every pool's relative stake {@code σ = poolStake/totalStake} lies in {@code [0, z0]},
 * giving a {@code maxPool} that comfortably fits a {@code long} (max supply {@code 45e15 < 2^63}).
 * But bean's from-genesis reserves are seeded approximately (defaulting to {@code
 * maxLovelaceSupply} without {@code --byron-genesis}) and drift; once {@code reserves ≥
 * maxLovelaceSupply} the {@code totalStake} used by the reward calc goes {@code ≤ 0}. A negative
 * {@code totalStake} turns the (uncapped) relative stake into a huge-magnitude value, so the
 * intermediate {@code maxPool = R/(1+a0) · s'} product exceeds {@code Long.MAX_VALUE} and {@code
 * Ratio.floorToLong} threw. Testnets never reach that state, so it was never caught.
 *
 * <p><b>Fix.</b> The reward-pot intermediates are carried as exact {@link BigInteger} (via {@code
 * optimalRewardExact}/{@code poolPotExact}) so a large intermediate can be combined into the final
 * per-credential reward before narrowing to a {@code long}; and the relative-stake terms are only
 * evaluated for a positive {@code totalStake} (a ledger-impossible {@code totalStake ≤ 0} yields a
 * {@code 0} pool pot — there is no circulating stake to reward — rather than a nonsensical,
 * silently negative or long-overflowing value). Both are no-ops for every well-formed ({@code
 * totalStake > 0}) input, so all testnet reward vectors stay byte-exact.
 */
final class Regression_54_MainnetRewardOverflow {

  private static final HexFormat HEX = HexFormat.of();
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L; // mainnet maxLovelaceSupply

  // Mainnet-scale reward parameters (rho/tau/a0/nOpt) exactly as parsed from the Shelley genesis.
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

  /**
   * The exact intermediate that overflowed, and the guard/wide handling that fixes it. With a
   * degenerate {@code totalStake < 0} at mainnet scale (reserves just past max supply, a large
   * delegated pool) the pre-fix {@code maxPool = R/(1+a0) · σ} product ran far past {@code
   * Long.MAX_VALUE}, and {@code Ratio.floorToLong} threw. We reconstruct that raw product to pin
   * the overflow, then assert the fixed helpers return a sensible {@code 0} (no circulating stake)
   * and that valid inputs are byte-exact.
   */
  @Test
  void optimalRewardIntermediateExceedsLongRangeButIsHandledWide() {
    long availableRewards = 33_600_000_000_000L; // ~ (1-tau) * rho * reserves at mainnet scale
    long poolStake = 40_000_000_000_000_000L; // 40e15 lovelace
    long totalStake = -1_000_000L; // reserves = maxSupply + 1e6 ⇒ totalStake < 0

    // Reconstruct the pre-fix intermediate (uncapped negative σ ⇒ maxPool = left · σ). Its
    // magnitude
    // is far past 2^63 — this is exactly the value whose narrowing to a long crashed the indexer.
    Ratio left = Ratio.ofLong(availableRewards).divide(Ratio.ONE.add(A0));
    Ratio sigma = Ratio.of(poolStake, totalStake); // negative denominator ⇒ large-magnitude
    BigInteger rawIntermediate = left.multiply(sigma).floor();
    assertTrue(
        rawIntermediate.abs().compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0,
        "the pre-fix maxPool intermediate exceeds Long.MAX_VALUE: " + rawIntermediate);
    org.junit.jupiter.api.Assertions.assertThrows(
        ArithmeticException.class,
        rawIntermediate::longValueExact,
        "narrowing that intermediate to a long is the crash");

    // Fixed behaviour: a ledger-impossible totalStake ≤ 0 has no circulating stake to reward ⇒ 0
    // (both the wide and the long-narrowing helpers agree — no overflow, no silent negative value).
    assertEquals(
        BigInteger.ZERO,
        Rewards.optimalRewardExact(availableRewards, A0, N_OPT, 0L, poolStake, totalStake));
    assertEquals(0L, Rewards.optimalReward(availableRewards, A0, N_OPT, 0L, poolStake, totalStake));

    // Valid inputs are byte-exact (same vectors as RewardsTest): a saturated pool at nOpt=10, a0=0
    // is capped at R·z0 = 1000·1/10 = 100.
    assertEquals(100L, Rewards.optimalReward(1000, Ratio.ZERO, 10, 0, 1000, 1000));
  }

  /**
   * The end-to-end fold: {@link RewardsCalculator#compute} at mainnet scale with {@code reserves ≥
   * maxLovelaceSupply} (the deterministic prod crash) must no longer throw and must return an
   * in-range, sensible result — no pool/member rewards (no circulating stake), with the pots still
   * evolving via the reserves-only monetary expansion + treasury tax.
   */
  @Test
  void computeAtMainnetScaleWithReservesAtOrAboveMaxSupplyDoesNotOverflow() {
    for (long reserves :
        new long[] {MAX_SUPPLY, MAX_SUPPLY + 1_000_000L, MAX_SUPPLY + 5_000_000_000L}) {
      RewardsCalculator.Result r = assertDoesNotThrow(() -> computeWithReserves(reserves));
      // No circulating stake ⇒ no rewards distributed.
      assertTrue(r.rewards().values().stream().allMatch(v -> v == 0L), "no rewards paid");
      // deltaTreasury = floor(tau * (incentives + fees)); with fees = 0 and incentives =
      // floor(rho * reserves): floor(1/5 * floor(3/1000 * reserves)).
      long incentives = RHO.multiply(Ratio.ofLong(reserves)).floorToLong();
      long expectedDeltaTreasury = TAU.multiply(Ratio.ofLong(incentives)).floorToLong();
      assertEquals(expectedDeltaTreasury, r.deltaTreasury(), "treasury tax on the reserves draw");
      // With no rewards paid, deltaReserves = incentives - availableRewards = incentives -
      // (incentives
      // - treasuryTax) = treasuryTax (a positive outflow to the treasury only).
      assertEquals(
          expectedDeltaTreasury, r.deltaReserves(), "net reserves outflow == treasury tax");
    }
  }

  /** A pool with a large delegated stake that produced blocks, at mainnet scale. */
  private static RewardsCalculator.Result computeWithReserves(long reserves) {
    byte[] pool = filled(28, 0xAA);
    byte[] otherIssuer = filled(28, 0xBB); // an unregistered issuer to bulk up the block count
    String poolHex = HEX.formatHex(pool);
    Credential deleg = key(0x01);
    Credential rewardAcct = key(0x03);
    Map<Credential, Long> stake = new HashMap<>();
    stake.put(deleg, 40_000_000_000_000_000L); // 40e15 lovelace delegated to the pool
    Map<Credential, byte[]> delegs = new HashMap<>();
    delegs.put(deleg, pool);
    StakeSnapshot snap = new StakeSnapshot(stake, delegs);
    PoolParameters pp =
        new PoolParameters(0L, 340_000_000L, Ratio.of(1, 50), rewardAcct, List.of());
    Map<String, Long> blocksByPool = new HashMap<>();
    blocksByPool.put(poolHex, 100L);
    blocksByPool.put(HEX.formatHex(otherIssuer), 21_500L);
    return RewardsCalculator.compute(
        snap,
        Map.of(poolHex, pp),
        blocksByPool,
        new Pots(0L, reserves, 0L),
        0L, // the frozen ssFee (sigma-7b): this fixture accrues no fees
        new RewardParams(RHO, TAU, A0, N_OPT),
        SLOT_COEFF_INVERSE,
        EPOCH_LENGTH,
        MAX_SUPPLY);
  }
}
