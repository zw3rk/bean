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

import java.math.BigInteger;

/**
 * The Conway (post-decentralisation, {@code d = 0}) epoch reward formulas, as exact rational
 * arithmetic floored to lovelace at the ledger's rounding points. Verified against the Amaru
 * reference (crates/amaru-ledger/src/summary). Note the two stake denominators: {@code activeStake}
 * (stake delegated to registered pools) is used <em>only</em> in apparent performance; every
 * relative-stake / pledge / saturation term divides by {@code totalStake = maxSupply − reserves}.
 */
public final class Rewards {

  private Rewards() {}

  /** The decentralization cap: when {@code d ≥ 4/5}, η is forced to 1 (cardano-ledger). */
  private static final Ratio D_CAP = Ratio.of(4, 5);

  /**
   * L-PLEDGE: a pool's declared pledge as the non-negative integer the wire actually carries.
   *
   * <p>{@code pool_params.pledge} is a {@code coin = uint}, so the certificate may declare anything
   * in {@code [0, 2^64−1]}, and upstream holds it as a {@code Coin} — a Haskell {@code Integer}
   * decoded through {@code Word64}. bean's decoder ({@code StakeDelegationCerts:530}) keeps the raw
   * 64 bits in a {@code long}, which is the right representation (the two re-encode sites, {@code
   * StakingQueryCodec} and {@code LedgerStateCheckpointCodec}, {@code writeUInt} them back
   * bit-for-bit), but it means every arithmetic <em>reading</em> of the value must be unsigned.
   * Read signed, {@code 2^64−1} is {@code −1}: it satisfies any pledge test and enters the
   * saturation term as a small negative relative pledge.
   *
   * <p>Not a decode-time range check: the network accepts such a registration, so rejecting it
   * would false-reject a canonical block (#156).
   */
  private static BigInteger pledgeExact(long pledge) {
    return ValueConservation.u64(pledge);
  }

  /**
   * A pool's declared cost as the non-negative integer the wire actually carries: the same unsigned
   * reading as {@link #pledgeExact}. {@code sppCost} is a {@code Coin} decoded through {@code
   * Word64} (cardano-ledger {@code a8202cd7f3}, State/StakePool.hs:703-704) and the POOL rule
   * bounds it only from below ({@code sppCost >= minPoolCost}, Shelley/Rules/Pool.hs: 252-259), so
   * a registration may declare any value up to 2^64-1. Read signed, 2^63 was a large negative
   * number: the pot was never {@code <= cost} and about 7.5e18 lovelace was credited to a pool's
   * delegators (upstream pays the operator the whole pot and the members nothing,
   * Shelley/Rewards.hs:122-125, :152-155).
   */
  private static BigInteger costExact(long cost) {
    return ValueConservation.u64(cost);
  }

  /**
   * η for Conway ({@code d = 0}): {@code blocksMade / floor(f · epochLength)}. Delegates to the
   * d-aware form below — the common call shape for the post-decentralisation eras.
   */
  public static Ratio efficiency(long blocksMade, long slotCoeffInverse, long epochLength) {
    return efficiency(blocksMade, slotCoeffInverse, epochLength, Ratio.ZERO);
  }

  /**
   * η with the decentralization parameter {@code d} (cardano-ledger {@code
   * PulsingReward.startStep}; lode/research/ledger/reward-decentralization.md):
   *
   * <ul>
   *   <li>{@code expectedBlocks = floor((1 − d) · f · epochLength)}, {@code f = 1/slotCoeffInverse}
   *       — the blocks expected from <em>stake pools</em> (the {@code (1 − d)} factor removes the
   *       BFT-overlay fraction);
   *   <li>{@code η = blocksMade / expectedBlocks}, <b>except</b> when {@code d ≥ 0.8} where {@code
   *       η = 1} (the ledger's decentralization cap).
   * </ul>
   *
   * The {@code min(1, η)} cap is applied in {@link #incentives}, not here (matching the ledger,
   * which caps in {@code ΔR1}). With no blocks made η is 0; never forced positive. Conway passes
   * {@code d = 0}, recovering {@code floor(f · epochLength)} exactly.
   */
  public static Ratio efficiency(
      long blocksMade, long slotCoeffInverse, long epochLength, Ratio d) {
    if (d.compareTo(D_CAP) >= 0) {
      return Ratio.ONE; // d ≥ 0.8: η forced to 1
    }
    // Defensive (task #56 class): slotCoeffInverse = 1/activeSlotCoeff is a positive genesis
    // parameter (≥ 1 on every real network — Preview/Preprod/mainnet all use f = 0.05 ⇒ 20), so
    // this never bites a valid ledger and the divide below is byte-exact. A degenerate /
    // uninitialised f ≤ 0 would otherwise make Ratio.ofLong(slotCoeffInverse) a zero-numerator that
    // .divide() turns into a zero-denominator throw. With no expected blocks η contributes 0.
    if (slotCoeffInverse <= 0) {
      return Ratio.ZERO;
    }
    long expectedBlocks =
        Ratio.ONE
            .subtract(d)
            .multiply(Ratio.ofLong(epochLength))
            .divide(Ratio.ofLong(slotCoeffInverse))
            .floorToLong(); // floor((1 − d) · f · epochLength)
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

  /**
   * Apparent performance for Conway ({@code d = 0}): {@code (n_pool / n_total) · activeStake /
   * poolStake}; 0 if the pool has no stake. Delegates to the d-aware form below — the common call
   * shape for the post-decentralisation eras.
   */
  public static Ratio apparentPerformance(Ratio blocksRatio, long activeStake, long poolStake) {
    return apparentPerformance(blocksRatio, activeStake, poolStake, Ratio.ZERO);
  }

  /**
   * Apparent performance with the decentralization parameter {@code d} (cardano-ledger {@code
   * Cardano.Ledger.Shelley.Rewards.mkApparentPerformance}):
   *
   * <pre>{@code
   * mkApparentPerformance d sigma blocksN blocksTotal
   *   | sigma == 0            = 0
   *   | unboundRational d<0.8 = beta / sigma
   *   | otherwise             = 1
   * }</pre>
   *
   * where {@code beta = blocksN / max(1, blocksTotal)} (the {@code blocksRatio} passed in) and
   * {@code sigma = poolStake / activeStake}, so {@code beta / sigma = blocksRatio · activeStake /
   * poolStake}. The guard order matters: {@code sigma == 0} (bean's {@code poolStake == 0}) returns
   * 0 <em>before</em> the {@code d} cap, so a stakeless pool is 0 even at {@code d ≥ 0.8}. Conway
   * passes {@code d = 0}, recovering {@code blocksRatio · activeStake / poolStake} exactly.
   */
  public static Ratio apparentPerformance(
      Ratio blocksRatio, long activeStake, long poolStake, Ratio d) {
    if (poolStake == 0) {
      return Ratio.ZERO; // sigma == 0 ⇒ 0, regardless of d (mkApparentPerformance's first guard)
    }
    if (d.compareTo(D_CAP) >= 0) {
      return Ratio.ONE; // d ≥ 0.8: apparent performance forced to 1 (the decentralization cap)
    }
    return blocksRatio.multiply(Ratio.ofLong(activeStake)).divide(Ratio.ofLong(poolStake));
  }

  /**
   * The optimal (saturated) pool reward {@code maxPool} as an exact wide {@link BigInteger}: {@code
   * R/(1+a0) · (s' + p'·a0·(s' − p'·(z0−s')/z0)/z0)} where {@code z0 = 1/nOpt}, {@code s'} and
   * {@code p'} are the pool's relative stake and pledge capped at {@code z0}.
   *
   * <p><b>Kept wide (task&nbsp;#54).</b> On a well-formed ledger {@code totalStake = maxSupply −
   * reserves > 0}, so {@code s'}/{@code p'} lie in {@code [0, z0]} and {@code maxPool} is a small
   * lovelace amount that fits a {@code long}. When bean's from-genesis reserves approximation
   * drifts {@code reserves ≥ maxSupply} (mainnet), {@code totalStake ≤ 0} makes {@code s'} a
   * large-magnitude value and this intermediate exceeds {@code Long.MAX_VALUE}. It is returned as a
   * {@link BigInteger} so it can be combined with apparent performance ({@link #poolPot}) before
   * being floored to the final in-range pot — rather than overflowing a {@code long} here. The
   * {@code long}-returning {@link #optimalReward} overload preserves the byte-exact API for callers
   * that know their inputs are in range.
   *
   * <p>{@code maxPool} without a pledge-leverage cap — the Conway shape, delegating with an unset
   * ({@code null}) leverage.
   */
  public static BigInteger optimalRewardExact(
      long availableRewards, Ratio a0, long nOpt, long pledge, long poolStake, long totalStake) {
    return optimalRewardExact(availableRewards, a0, nOpt, pledge, poolStake, totalStake, null);
  }

  /**
   * The optimal (saturated) pool reward with the Dijkstra CIP-50 pledge-leverage cap: {@code
   * sigma'} is additionally capped at {@code maxPledgeLeverage * pR} when {@code maxPledgeLeverage}
   * is set (cardano-ledger {@code a8202cd7f3}, {@code State/SnapShots.hs:141-166}, {@code
   * Shelley/Rewards.hs:361,385}), and the floored reward is clamped at {@code 0} so a leverage
   * below one (upstream {@code UPSTREAM-LEDGER-1}, which pays a negative pool reward into {@code
   * compactCoinOrError}) can never produce a negative {@code maxPool} here.
   */
  public static BigInteger optimalRewardExact(
      long availableRewards,
      Ratio a0,
      long nOpt,
      long pledge,
      long poolStake,
      long totalStake,
      Ratio maxPledgeLeverage) {
    // Relative stake / pledge (σ = poolStake/totalStake, capped at z0) are only defined for a
    // positive totalStake. On a well-formed ledger totalStake = maxSupply − reserves > 0 always, so
    // this guard is a no-op (byte-exact). It only bites when bean's from-genesis approximate
    // reserves
    // drift to reserves ≥ maxSupply makes totalStake ≤ 0 — a ledger-impossible state that would
    // otherwise divide by a non-positive denominator (zero ⇒ ArithmeticException, negative ⇒ a
    // nonsensical, long-overflowing maxPool). There is no circulating stake to reward, so the
    // pool's
    // maxPool is 0 (task #54).
    if (totalStake <= 0) {
      return BigInteger.ZERO;
    }
    // Defensive (task #56 class): nOpt (the desired pool count k) is ≥ 1 on every real network
    // (mainnet k = 500), so z0 = 1/nOpt is well-defined and this never bites a valid ledger. A
    // degenerate nOpt ≤ 0 would make Ratio.of(1, nOpt) a zero-denominator throw; with no saturation
    // target there is nothing to reward ⇒ 0.
    if (nOpt <= 0) {
      return BigInteger.ZERO;
    }
    Ratio z0 = Ratio.of(1, nOpt);
    // L-PLEDGE: p' = min(z0, pledge/totalStake) over the UNSIGNED declared pledge. Read signed, a
    // 2^64−1 pledge is −1 and yields a small negative p' instead of saturating at z0.
    Ratio rawPledge = new Ratio(pledgeExact(pledge), BigInteger.valueOf(totalStake));
    Ratio cappedPledge = z0.min(rawPledge);
    Ratio cappedStake = z0.min(Ratio.of(poolStake, totalStake));
    // CIP-50 (Dijkstra key 38): sigma' = min(sigma, z0, maxPledgeLeverage * pR), with the RAW
    // relative pledge pR (cardano-ledger 505fa722 SnapShots.hs:132-141 maxPool'); only the later
    // p' = min pR z0 factor is z0-capped. CN8: using the capped pledge here under-paid a leverage
    // below one whenever pR > z0 (sigma' = l*z0 instead of l*pR).
    Ratio sigmaPrime = cappedStake;
    if (maxPledgeLeverage != null) {
      sigmaPrime = sigmaPrime.min(maxPledgeLeverage.multiply(rawPledge));
    }
    Ratio left = Ratio.ofLong(availableRewards).divide(Ratio.ONE.add(a0));
    // z0Factor = (s' − p'·(z0 − s')/z0) / z0
    Ratio z0Factor =
        sigmaPrime.subtract(cappedPledge.multiply(z0.subtract(sigmaPrime)).divide(z0)).divide(z0);
    Ratio right = sigmaPrime.add(cappedPledge.multiply(a0).multiply(z0Factor));
    BigInteger floored = left.multiply(right).floor();
    // A saturated pledge with almost no stake (or a leverage below one) makes the bracket
    // negative; the ledger never pays a negative maxPool (UPSTREAM-LEDGER-1 crashes upstream's
    // compactCoinOrError on exactly this). Clamp at zero.
    return floored.signum() < 0 ? BigInteger.ZERO : floored;
  }

  /**
   * {@code maxPool} narrowed to a {@code long} — the byte-exact API kept for direct callers/tests
   * whose inputs are in-range. Delegates to {@link #optimalRewardExact}; throws if the (degenerate)
   * value exceeds {@code long} range.
   */
  public static long optimalReward(
      long availableRewards, Ratio a0, long nOpt, long pledge, long poolStake, long totalStake) {
    return optimalRewardExact(availableRewards, a0, nOpt, pledge, poolStake, totalStake)
        .longValueExact();
  }

  /**
   * {@code maxPool} narrowed to a {@code long} with the Dijkstra CIP-50 pledge-leverage cap (key
   * 38, {@code null} when unset) — the byte-exact API for direct callers whose inputs are in range.
   * Delegates to {@link #optimalRewardExact(long, Ratio, long, long, long, long, Ratio)}.
   */
  public static long optimalReward(
      long availableRewards,
      Ratio a0,
      long nOpt,
      long pledge,
      long poolStake,
      long totalStake,
      Ratio maxPledgeLeverage) {
    return optimalRewardExact(
            availableRewards, a0, nOpt, pledge, poolStake, totalStake, maxPledgeLeverage)
        .longValueExact();
  }

  /**
   * The pool's actual reward pot as an exact wide {@link BigInteger}: {@code
   * floor(apparentPerformance · maxPool)} if the pledge is met, else 0. Takes the wide {@code
   * maxPool} from {@link #optimalRewardExact} so the product is formed in {@link BigInteger}
   * (task&nbsp;#54).
   */
  public static BigInteger poolPotExact(
      long pledge, long ownerStake, Ratio apparentPerformance, BigInteger optimalReward) {
    // L-PLEDGE: the pledge is a wire uint held as raw bits, so the test is unsigned. Signed, a
    // 2^64−1 pledge reads as −1, is "met" by every owner stake, and the pool is paid its full pot
    // where upstream (mkPoolRewardInfo, pledge as an Integer Coin) pays it mempty.
    // CN100: the owner stake is a uint64 held as raw bits too; read it unsigned (a stake at or
    // above 2^63 is a positive Integer Coin upstream, Shelley/Rewards.hs:360).
    if (pledgeExact(pledge).compareTo(ValueConservation.u64(ownerStake)) > 0) {
      return BigInteger.ZERO; // pledge not met: the pool earns nothing
    }
    return apparentPerformance.multiply(new Ratio(optimalReward, BigInteger.ONE)).floor();
  }

  /**
   * The pool's actual reward pot: floor(apparentPerformance · optimalReward) if the pledge is met,
   * else 0.
   */
  public static long poolPot(
      long pledge, long ownerStake, Ratio apparentPerformance, long optimalReward) {
    return poolPotExact(pledge, ownerStake, apparentPerformance, BigInteger.valueOf(optimalReward))
        .longValueExact();
  }

  /**
   * The operator's reward from a wide {@link BigInteger} pot: {@code cost + floor((m +
   * (1−m)·s/σ)·(pot −cost))}, or the whole pot if {@code pot ≤ cost}. The result is the
   * <em>final</em> in-range lovelace amount and is narrowed to a {@code long} here (task&nbsp;#54).
   */
  public static long leaderRewardExact(
      BigInteger poolPot,
      long cost,
      Ratio margin,
      long poolStake,
      long ownerStake,
      long totalStake) {
    BigInteger costBig = costExact(cost);
    if (poolPot.compareTo(costBig) <= 0) {
      return poolPot.longValueExact();
    }
    // Degenerate denominators (task #56, same class as #54). The margin factor divides by the
    // pool's relative stake σ = poolStake/totalStake. On a well-formed ledger any pool that reaches
    // poolPot > cost has poolStake > 0 AND totalStake > 0: poolPot = floor(apparentPerformance ·
    // maxPool), and apparentPerformance is 0 whenever poolStake == 0 (RewardsCalculator; mirroring
    // upstream mkApparentPerformance's sigmaA == 0 guard, cardano-ledger
    // eras/shelley/.../Rewards.hs), which forces poolPot == 0 ≤ cost — the early return above. So
    // this guard is a proven no-op for every valid state; it only bites a degenerate direct call or
    // the from-genesis reserves drift (totalStake ≤ 0, #54) where σ's numerator (poolStake) or
    // denominator (totalStake) is zero. A pool with no relative stake earns no leader reward.
    if (poolStake == 0 || totalStake <= 0) {
      return 0;
    }
    // CN100: pool and owner stake are uint64 held as raw bits; read them unsigned.
    BigInteger total = BigInteger.valueOf(totalStake);
    Ratio sigma = new Ratio(ValueConservation.u64(poolStake), total);
    Ratio ownerRelative = new Ratio(ValueConservation.u64(ownerStake), total);
    Ratio marginFactor =
        margin.add(Ratio.ONE.subtract(margin).multiply(ownerRelative).divide(sigma));
    return costBig
        .add(
            BigInteger.valueOf(
                marginFactor
                    .multiply(new Ratio(poolPot.subtract(costBig), BigInteger.ONE))
                    .floorToLong()))
        .longValueExact();
  }

  /**
   * The operator's reward: {@code cost + floor((m + (1−m)·s/σ)·(pot−cost))}, or the whole pot if
   * pot ≤ cost.
   */
  public static long leaderReward(
      long poolPot, long cost, Ratio margin, long poolStake, long ownerStake, long totalStake) {
    return leaderRewardExact(
        BigInteger.valueOf(poolPot), cost, margin, poolStake, ownerStake, totalStake);
  }

  /**
   * A pool's per-lovelace member rate from a wide {@link BigInteger} pot: {@code
   * (1−m)·(pot−cost)/σ} with {@code σ = poolStake} (the {@code totalStake} denominators of the
   * relative-stake and member-share terms cancel), or {@link Ratio#ZERO} if {@code pot ≤ cost} or
   * the denominators are degenerate. Factored out of {@link #memberRewardExact} so the per-pool
   * rate is computed once, not once per delegator.
   */
  static Ratio memberRewardRateExact(
      BigInteger poolPot, long cost, Ratio margin, long poolStake, long totalStake) {
    BigInteger costBig = costExact(cost);
    // CN100: poolStake is a uint64 held as raw bits (>= 2^63 reads negative); only zero is "none".
    if (poolPot.compareTo(costBig) <= 0 || poolStake == 0 || totalStake <= 0) {
      return Ratio.ZERO;
    }
    BigInteger avail = poolPot.subtract(costBig);
    return new Ratio(
        margin.denominator().subtract(margin.numerator()).multiply(avail),
        margin.denominator().multiply(ValueConservation.u64(poolStake)));
  }

  /**
   * A delegator's reward at a {@link #memberRewardRateExact} rate: {@code floor(rate·memberStake)};
   * 0 for no stake or a non-positive rate.
   */
  static long memberRewardFromRate(Ratio rate, long memberStake) {
    // CN100: memberStake is a uint64 held as raw bits; only zero is "no stake".
    if (memberStake == 0 || rate.numerator().signum() <= 0) {
      return 0;
    }
    return rate.numerator()
        .multiply(ValueConservation.u64(memberStake))
        .divide(rate.denominator())
        .longValueExact();
  }

  /**
   * A delegator's reward from a wide {@link BigInteger} pot: {@code floor((1−m)·(pot−cost)·t/σ)}; 0
   * if {@code pot ≤ cost} (owners handled by the caller). The final in-range lovelace amount,
   * narrowed to a {@code long} here (task&nbsp;#54).
   */
  public static long memberRewardExact(
      BigInteger poolPot,
      long cost,
      Ratio margin,
      long memberStake,
      long poolStake,
      long totalStake) {
    return memberRewardFromRate(
        memberRewardRateExact(poolPot, cost, margin, poolStake, totalStake), memberStake);
  }

  /**
   * A delegator's reward: {@code floor((1−m)·(pot−cost)·t/σ)}; 0 if pot ≤ cost (owners handled by
   * the caller).
   */
  public static long memberReward(
      long poolPot, long cost, Ratio margin, long memberStake, long poolStake, long totalStake) {
    return memberRewardExact(
        BigInteger.valueOf(poolPot), cost, margin, memberStake, poolStake, totalStake);
  }
}
