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

/**
 * The Conway (post-decentralisation, {@code d = 0}) epoch reward formulas, as
 * exact rational arithmetic floored to lovelace at the ledger's rounding points.
 * Verified against the Amaru reference (crates/amaru-ledger/src/summary). Note
 * the two stake denominators: {@code activeStake} (stake delegated to registered
 * pools) is used <em>only</em> in apparent performance; every relative-stake /
 * pledge / saturation term divides by {@code totalStake = maxSupply − reserves}.
 */
public final class Rewards {

  private Rewards() {}

  /**
   * η = {@code blocksMade / expectedBlocks}, where {@code expectedBlocks = floor(f · epochLength)}
   * and {@code f = 1/slotCoeffInverse} (cardano-ledger {@code eta}; Conway has {@code d = 0}, so the
   * {@code (1 − d)} factor is 1). The {@code floor} on the denominator matches the ledger exactly —
   * the prior {@code blocksMade·(1/f)/epochLength} form only coincided when {@code f·epochLength}
   * was integral. With no blocks made η is 0 (no monetary-expansion contribution), never forced to a
   * positive value.
   */
  public static Ratio efficiency(long blocksMade, long slotCoeffInverse, long epochLength) {
    long expectedBlocks = epochLength / slotCoeffInverse; // floor(f · epochLength), f = 1/slotCoeffInverse
    if (expectedBlocks == 0) {
      return Ratio.ZERO; // degenerate epoch (no expected blocks): avoid division by zero
    }
    return Ratio.of(blocksMade, expectedBlocks);
  }

  /** ΔR1 = floor(min(1, η) · ρ · reserves) — the monetary-expansion reward pot. */
  public static long incentives(Ratio efficiency, Ratio rho, long reserves) {
    return Ratio.ONE.min(efficiency).multiply(rho).multiply(Ratio.ofLong(reserves)).floorToLong();
  }

  /** ΔT1 = floor(τ · totalRewards) — the treasury tax on the pot. */
  public static long treasuryTax(Ratio tau, long totalRewards) {
    return tau.multiply(Ratio.ofLong(totalRewards)).floorToLong();
  }

  /** Apparent performance = (n_pool / n_total) · activeStake / poolStake; 0 if the pool has no stake. */
  public static Ratio apparentPerformance(Ratio blocksRatio, long activeStake, long poolStake) {
    if (poolStake == 0) {
      return Ratio.ZERO;
    }
    return blocksRatio.multiply(Ratio.ofLong(activeStake)).divide(Ratio.ofLong(poolStake));
  }

  /**
   * The optimal (saturated) pool reward {@code maxPool}: {@code R/(1+a0) · (s' +
   * p'·a0·(s' − p'·(z0−s')/z0)/z0)} where {@code z0 = 1/nOpt}, {@code s'} and
   * {@code p'} are the pool's relative stake and pledge capped at {@code z0}.
   */
  public static long optimalReward(
      long availableRewards, Ratio a0, long nOpt, long pledge, long poolStake, long totalStake) {
    Ratio z0 = Ratio.of(1, nOpt);
    Ratio cappedPledge = z0.min(Ratio.of(pledge, totalStake));
    Ratio cappedStake = z0.min(Ratio.of(poolStake, totalStake));
    Ratio left = Ratio.ofLong(availableRewards).divide(Ratio.ONE.add(a0));
    // z0Factor = (s' − p'·(z0 − s')/z0) / z0
    Ratio z0Factor =
        cappedStake.subtract(cappedPledge.multiply(z0.subtract(cappedStake)).divide(z0)).divide(z0);
    Ratio right = cappedStake.add(cappedPledge.multiply(a0).multiply(z0Factor));
    return left.multiply(right).floorToLong();
  }

  /** The pool's actual reward pot: floor(apparentPerformance · optimalReward) if the pledge is met, else 0. */
  public static long poolPot(long pledge, long ownerStake, Ratio apparentPerformance, long optimalReward) {
    if (pledge > ownerStake) {
      return 0; // pledge not met: the pool earns nothing
    }
    return apparentPerformance.multiply(Ratio.ofLong(optimalReward)).floorToLong();
  }

  /** The operator's reward: {@code cost + floor((m + (1−m)·s/σ)·(pot−cost))}, or the whole pot if pot ≤ cost. */
  public static long leaderReward(
      long poolPot, long cost, Ratio margin, long poolStake, long ownerStake, long totalStake) {
    if (poolPot <= cost) {
      return poolPot;
    }
    Ratio sigma = Ratio.of(poolStake, totalStake);
    Ratio ownerRelative = totalStake == 0 ? Ratio.ZERO : Ratio.of(ownerStake, totalStake);
    Ratio marginFactor =
        margin.add(Ratio.ONE.subtract(margin).multiply(ownerRelative).divide(sigma));
    return cost + marginFactor.multiply(Ratio.ofLong(poolPot - cost)).floorToLong();
  }

  /** A delegator's reward: {@code floor((1−m)·(pot−cost)·t/σ)}; 0 if pot ≤ cost (owners handled by the caller). */
  public static long memberReward(
      long poolPot, long cost, Ratio margin, long memberStake, long poolStake, long totalStake) {
    if (poolPot <= cost) {
      return 0;
    }
    Ratio sigma = Ratio.of(poolStake, totalStake);
    Ratio memberRelative = Ratio.of(memberStake, totalStake);
    return Ratio.ONE
        .subtract(margin)
        .multiply(Ratio.ofLong(poolPot - cost))
        .multiply(memberRelative)
        .divide(sigma)
        .floorToLong();
  }
}
