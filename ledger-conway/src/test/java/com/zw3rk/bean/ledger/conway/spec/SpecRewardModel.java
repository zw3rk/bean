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
package com.zw3rk.bean.ledger.conway.spec;

import com.zw3rk.bean.ledger.conway.Credential;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * An EXECUTABLE FORMAL MODEL of the cardano-ledger epoch reward update, transcribed equation by
 * equation from the exact revision the musashi (magic-164) network runs — cardano-ledger {@code
 * f3104f00f} as pinned by ouroboros-consensus {@code 6dc84b8} (branch {@code leios-prototype}) —
 * and used ONLY to verify {@code RewardsCalculator} differentially (σ-7). Every equation cites its
 * Haskell source. The arithmetic here is deliberately INDEPENDENT of production code: its own
 * exact-fraction type, its own floors — so a defect in bean's {@code Ratio}/{@code Rewards}
 * helpers cannot hide by being reused on both sides of the comparison.
 *
 * <p>The model is {@code startStep} + {@code completeRupd} ({@code
 * Shelley/LedgerState/PulsingReward.hs:89-212,242-280}) over one epoch boundary:
 *
 * <ul>
 *   <li>expectedBlocks = floor((1 − d) · slotsPerEpoch / slotCoeffInverse) ({@code
 *       PulsingReward.hs:127-129});
 *   <li>η = blocksMade / expectedBlocks ({@code :133-138}), 0 when expectedBlocks = 0;
 *   <li>ΔR1 = floor(min(1, η) · ρ · reserves) ({@code :121-125});
 *   <li>rPot = feeSS + ΔR1 ({@code :139}) — feeSS is the fee pot FROZEN at the previous boundary's
 *       SNAP ({@code Snap.hs:96-102}), never the live pot;
 *   <li>ΔT1 = floor(τ · rPot); R = rPot − ΔT1 ({@code :140-141});
 *   <li>totalStake = maxSupply − reserves ({@code circulation}, {@code :144,304-306});
 *   <li>per pool ({@code mkPoolRewardInfo}, {@code Rewards.hs:331-393}): a pool with NO blocks in
 *       nesBprev earns NOTHING at all (the {@code Left} short-circuit, {@code :351-355}); else σ =
 *       poolStake/totalStake, σA = poolStake/totalActiveStake, β = blocks/max(1, blocksTotal),
 *       appPerf = d &lt; 0.8 ? β/σA : 1 ({@code mkApparentPerformance}, {@code Rewards.hs:86-97});
 *       maxP = pledge ≤ ownerStake ? maxPool' : 0 ({@code :359-362}); maxPool' per {@code
 *       SnapShots.hs:120-139} (one floor); pot = floor(appPerf · maxP) ({@code :363-364}, the
 *       second floor);
 *   <li>leader = pot ≤ cost ? pot : cost + floor((pot − cost) · (m + (1 − m) · s/σ)) with s =
 *       ownerStake/totalStake ({@code calcStakePoolOperatorReward}, {@code Rewards.hs:122-127});
 *   <li>member = pot ≤ cost ? 0 : floor((pot − cost) · (1 − m) · t/σ) with t =
 *       memberStake/totalStake ({@code calcStakePoolMemberReward}, {@code Rewards.hs:152-157});
 *       key-hash owners delegated to their own pool are excluded ({@code notPoolOwner}, {@code
 *       Rewards.hs:282-288}); script-credential owners are NOT excluded;
 *   <li>ΔT = ΔT1; ΔR(outflow) = ΔR1 − (R − Σ paid) ({@code completeRupd :265,272-278}, sign
 *       converted to bean's positive-outflow convention); feesConsumed = feeSS ({@code deltaF =
 *       −feesSS}).
 * </ul>
 */
public final class SpecRewardModel {

  private SpecRewardModel() {}

  /** One pool's parameters as the reward calculation consumes them. */
  public record Pool(
      long cost,
      Frac margin,
      long pledge,
      Set<Credential> owners,
      Credential rewardAccount,
      byte[] poolId) {}

  /** The model's verdict: per-credential rewards plus the pot deltas. */
  public record Update(
      Map<Credential, Long> rewards, long deltaTreasury, long deltaReservesOutflow,
      long feesConsumed) {}

  /**
   * The reward update, exactly as the pinned ledger computes it.
   *
   * @param stake the GO snapshot: credential → frozen lovelace (UTxO half + reward balance)
   * @param delegations the GO snapshot's credential → pool-id delegations
   * @param pools pool-id hex → parameters (the model's stand-in for the snapshot-frozen params)
   * @param blocksByPool nesBprev: pool-id hex → blocks made
   * @param reserves the reserves at the boundary
   * @param feeSS the FROZEN fee snapshot (upstream ssFee), NOT the live pot
   * @param d the decentralisation parameter the era's pparams expose — 0 for Babbage and later
   *     ({@code ppDG = to (const minBound)}, {@code Conway/PParams.hs:855},
   *     {@code Dijkstra/PParams.hs:417})
   */
  public static Update compute(
      Map<Credential, Long> stake,
      Map<Credential, byte[]> delegations,
      Map<String, Pool> pools,
      Map<String, Long> blocksByPool,
      long reserves,
      long feeSS,
      Frac rho,
      Frac tau,
      Frac a0,
      long nOpt,
      Frac d,
      long slotCoeffInverse,
      long slotsPerEpoch,
      long maxSupply) {
    long blocksTotal = blocksByPool.values().stream().mapToLong(Long::longValue).sum();

    // PulsingReward.hs:127-138 — expectedBlocks + eta.
    long expectedBlocks =
        Frac.ONE
            .sub(d)
            .mul(Frac.of(slotsPerEpoch))
            .div(Frac.of(slotCoeffInverse))
            .floor()
            .longValueExact();
    Frac eta = expectedBlocks == 0 ? Frac.ZERO : Frac.of(blocksTotal, expectedBlocks);

    // PulsingReward.hs:121-125 — deltaR1 = floor(min(1, eta) * rho * reserves).
    long deltaR1 =
        Frac.min(Frac.ONE, eta).mul(rho).mul(Frac.of(reserves)).floor().longValueExact();

    // PulsingReward.hs:139-141 — rPot from the FROZEN ssFee; treasury cut; R.
    long rPot = feeSS + deltaR1;
    long deltaT1 = tau.mul(Frac.of(rPot)).floor().longValueExact();
    long bigR = rPot - deltaT1;

    // PulsingReward.hs:144 — circulation, the denominator of every relative-stake term.
    long totalStake = maxSupply - reserves;

    // The GO snapshot's per-pool stake and its own total active stake (SnapShots.hs:418).
    Map<String, Long> poolStake = new HashMap<>();
    long totalActiveStake = 0;
    java.util.HexFormat hex = java.util.HexFormat.of();
    for (Map.Entry<Credential, Long> e : stake.entrySet()) {
      byte[] pool = delegations.get(e.getKey());
      if (pool == null) {
        continue;
      }
      poolStake.merge(hex.formatHex(pool), e.getValue(), Long::sum);
      totalActiveStake += e.getValue();
    }

    Map<Credential, Long> rewards = new HashMap<>();
    Map<String, Long> poolPots = new HashMap<>();
    Map<String, Pool> poolWithBlocks = new HashMap<>();
    for (Map.Entry<String, Pool> e : pools.entrySet()) {
      String poolId = e.getKey();
      Pool pp = e.getValue();
      long blocksN = blocksByPool.getOrDefault(poolId, 0L);
      if (blocksN == 0) {
        continue; // Rewards.hs:351-355: no blocks in nesBprev — NO rewards at all (Left).
      }
      poolWithBlocks.put(poolId, pp);
      long stakeN = poolStake.getOrDefault(poolId, 0L);
      long ownerStake = ownerStake(pp, poolId, stake, delegations, hex);

      // Rewards.hs:390-393 — the two sigmas, plus the relative pledge.
      Frac sigma = totalStake == 0 ? Frac.ZERO : Frac.of(stakeN, totalStake);
      Frac sigmaA = totalActiveStake == 0 ? Frac.ZERO : Frac.of(stakeN, totalActiveStake);
      Frac relPledge = totalStake == 0 ? Frac.ZERO : Frac.of(pp.pledge(), totalStake);

      // Rewards.hs:359-362 — pledge-met gate, then maxPool' (SnapShots.hs:120-139).
      long maxP = 0;
      if (pp.pledge() <= ownerStake && totalStake > 0 && nOpt > 0) {
        Frac z0 = Frac.of(1, nOpt);
        Frac sigmaP = Frac.min(sigma, z0);
        Frac pP = Frac.min(relPledge, z0);
        Frac factor4 = z0.sub(sigmaP).div(z0);
        Frac factor3 = sigmaP.sub(pP.mul(factor4)).div(z0);
        Frac factor2 = sigmaP.add(pP.mul(a0).mul(factor3));
        Frac factor1 = Frac.of(bigR).div(Frac.ONE.add(a0));
        maxP = factor1.mul(factor2).floor().longValueExact();
      }

      // Rewards.hs:86-97 — mkApparentPerformance; :363-364 — the second floor.
      Frac appPerf;
      if (sigmaA.isZero()) {
        appPerf = Frac.ZERO;
      } else if (d.compareTo(Frac.of(8, 10)) < 0) {
        appPerf = Frac.of(blocksN, Math.max(1, blocksTotal)).div(sigmaA);
      } else {
        appPerf = Frac.ONE;
      }
      long pot = appPerf.mul(Frac.of(maxP)).floor().longValueExact();
      poolPots.put(poolId, pot);

      // Rewards.hs:122-127 — the operator reward, credited to the pool's reward account.
      long leader;
      if (pot <= pp.cost()) {
        leader = pot;
      } else {
        Frac s = totalStake == 0 ? Frac.ZERO : Frac.of(ownerStake, totalStake);
        Frac share =
            sigma.isZero()
                ? pp.margin()
                : pp.margin().add(Frac.ONE.sub(pp.margin()).mul(s.div(sigma)));
        leader = pp.cost() + Frac.of(pot - pp.cost()).mul(share).floor().longValueExact();
      }
      rewards.merge(pp.rewardAccount(), leader, Long::sum);
    }

    // Member rewards: the pulser walks the GO snapshot per credential (PulsingReward.hs:205-211).
    for (Map.Entry<Credential, Long> e : stake.entrySet()) {
      Credential cred = e.getKey();
      byte[] pool = delegations.get(cred);
      if (pool == null) {
        continue;
      }
      String poolId = hex.formatHex(pool);
      Pool pp = poolWithBlocks.get(poolId);
      if (pp == null) {
        continue; // pool made no blocks (or is unknown): no member rewards either.
      }
      // Rewards.hs:282-288,311 — key-hash owners of this very pool earn no member reward.
      if (!cred.isScript() && pp.owners().contains(cred)) {
        continue;
      }
      long pot = poolPots.getOrDefault(poolId, 0L);
      long member;
      if (pot <= pp.cost()) {
        member = 0;
      } else {
        long stakeN = poolStake.getOrDefault(poolId, 0L);
        Frac sigma = totalStake == 0 ? Frac.ZERO : Frac.of(stakeN, totalStake);
        Frac t = totalStake == 0 ? Frac.ZERO : Frac.of(e.getValue(), totalStake);
        member =
            sigma.isZero()
                ? 0
                : Frac.of(pot - pp.cost())
                    .mul(Frac.ONE.sub(pp.margin()))
                    .mul(t.div(sigma))
                    .floor()
                    .longValueExact();
      }
      if (member > 0) {
        rewards.merge(cred, member, Long::sum);
      }
    }

    // completeRupd (PulsingReward.hs:265,272-278): deltaR2 = R − paid flows back to the reserves;
    // in bean's positive-outflow convention deltaReserves = deltaR1 − deltaR2.
    long paid = rewards.values().stream().mapToLong(Long::longValue).sum();
    long deltaReservesOutflow = deltaR1 - (bigR - paid);
    return new Update(rewards, deltaT1, deltaReservesOutflow, feeSS);
  }

  /** Owner stake: the frozen stake of the pool's owners that delegate to this very pool. */
  private static long ownerStake(
      Pool pp,
      String poolId,
      Map<Credential, Long> stake,
      Map<Credential, byte[]> delegations,
      java.util.HexFormat hex) {
    long sum = 0;
    for (Credential owner : pp.owners()) {
      byte[] target = delegations.get(owner);
      if (target != null && hex.formatHex(target).equals(poolId)) {
        sum += stake.getOrDefault(owner, 0L);
      }
    }
    return sum;
  }

  /**
   * An exact fraction over {@link BigInteger}, independent of production {@code Ratio}: sign kept
   * in the numerator, no reduction needed for correctness (comparisons cross-multiply; {@code
   * floor} divides once). Haskell's {@code Rational} semantics for the operations used here.
   */
  public record Frac(BigInteger num, BigInteger den) implements Comparable<Frac> {
    public static final Frac ZERO = new Frac(BigInteger.ZERO, BigInteger.ONE);
    public static final Frac ONE = new Frac(BigInteger.ONE, BigInteger.ONE);

    public Frac {
      if (den.signum() == 0) {
        throw new ArithmeticException("zero denominator");
      }
      if (den.signum() < 0) {
        num = num.negate();
        den = den.negate();
      }
    }

    public static Frac of(long n) {
      return new Frac(BigInteger.valueOf(n), BigInteger.ONE);
    }

    public static Frac of(long n, long d) {
      return new Frac(BigInteger.valueOf(n), BigInteger.valueOf(d));
    }

    public Frac add(Frac o) {
      return new Frac(num.multiply(o.den).add(o.num.multiply(den)), den.multiply(o.den));
    }

    public Frac sub(Frac o) {
      return new Frac(num.multiply(o.den).subtract(o.num.multiply(den)), den.multiply(o.den));
    }

    public Frac mul(Frac o) {
      return new Frac(num.multiply(o.num), den.multiply(o.den));
    }

    public Frac div(Frac o) {
      if (o.num.signum() == 0) {
        throw new ArithmeticException("divide by zero fraction");
      }
      return new Frac(num.multiply(o.den), den.multiply(o.num));
    }

    public boolean isZero() {
      return num.signum() == 0;
    }

    public static Frac min(Frac a, Frac b) {
      return a.compareTo(b) <= 0 ? a : b;
    }

    /** Haskell {@code floor}: round toward negative infinity. */
    public BigInteger floor() {
      BigInteger[] qr = num.divideAndRemainder(den);
      if (qr[1].signum() < 0) {
        return qr[0].subtract(BigInteger.ONE);
      }
      return qr[0];
    }

    @Override
    public int compareTo(Frac o) {
      return num.multiply(o.den).compareTo(o.num.multiply(den));
    }
  }
}
