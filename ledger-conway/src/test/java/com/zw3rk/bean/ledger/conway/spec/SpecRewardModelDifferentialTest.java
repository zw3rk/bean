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

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.RewardsCalculator;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * σ-7: differential verification of {@link RewardsCalculator} against the independent executable
 * transcription of the pinned upstream ledger ({@link SpecRewardModel}). Bit-exact equality of the
 * full per-credential reward map and both pot deltas, over randomized universes engineered to hit
 * the musashi regime (many near-equal pools ordered by accrued rewards) plus every documented edge:
 * pledge-not-met, zero-block pools, pot ≤ cost, key-hash owner exclusion vs script owners,
 * saturation (σ > z0), and undelegated stake.
 */
final class SpecRewardModelDifferentialTest {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private record Universe(
      Map<Credential, Long> stake,
      Map<Credential, byte[]> delegations,
      Map<String, PoolParameters> pools,
      Map<String, SpecRewardModel.Pool> modelPools,
      Map<String, Long> blocks,
      long reserves,
      long feeSS) {}

  /** One randomized universe; deterministic per seed. */
  private static Universe universe(long seed) {
    Random r = new Random(seed);
    int nPools = 2 + r.nextInt(8);
    Map<Credential, Long> stake = new HashMap<>();
    Map<Credential, byte[]> delegations = new HashMap<>();
    Map<String, PoolParameters> pools = new HashMap<>();
    Map<String, SpecRewardModel.Pool> modelPools = new HashMap<>();
    Map<String, Long> blocks = new HashMap<>();
    int credId = 1;
    for (int p = 0; p < nPools; p++) {
      byte[] poolId = filled(28, 0xA0 + p);
      String poolHex = HEX.formatHex(poolId);
      Credential ownerCred =
          r.nextInt(5) == 0 ? Credential.scriptHash(filled(28, credId++)) : key(credId++);
      Credential rewardAccount = r.nextBoolean() ? ownerCred : key(credId++);
      // The musashi regime: near-equal 1e12 delegations separated by reward-scale amounts.
      long ownerStake = 1_000_000_000_000L + r.nextInt(50_000_000) * 100L;
      boolean ownerDelegates = r.nextInt(4) != 0;
      if (ownerDelegates) {
        stake.put(ownerCred, ownerStake);
        delegations.put(ownerCred, poolId);
      }
      int members = r.nextInt(4);
      for (int m = 0; m < members; m++) {
        Credential cred = key(credId++);
        stake.put(cred, 1_000_000_000_000L + r.nextInt(1_000_000_000));
        delegations.put(cred, poolId);
      }
      long pledge =
          switch (r.nextInt(4)) {
            case 0 -> 0L;
            case 1 -> ownerStake / 2; // met
            case 2 -> ownerStake; // exactly met
            default -> ownerStake + 1 + r.nextInt(1000); // NOT met (or owner undelegated)
          };
      long cost = 170_000_000L + r.nextInt(3) * 100_000_000L;
      Ratio margin = Ratio.of(r.nextInt(4), 20); // 0 .. 0.15
      SpecRewardModel.Frac marginF =
          new SpecRewardModel.Frac(margin.numerator(), margin.denominator());
      pools.put(
          poolHex,
          new PoolParameters(
              pledge,
              cost,
              margin,
              rewardAccount,
              List.of(ownerCred),
              List.of(),
              Optional.empty(),
              Optional.empty(),
              Optional.empty()));
      modelPools.put(
          poolHex,
          new SpecRewardModel.Pool(cost, marginF, pledge, Set.of(ownerCred), rewardAccount, poolId));
      // Poisson-ish per-pool blocks, some pools at 0 (the Left short-circuit).
      blocks.put(poolHex, (long) Math.max(0, r.nextInt(30) - 3));
    }
    // Undelegated stake: counts nowhere (neither a pool nor the active-stake denominator).
    stake.put(key(credId++), 5_000_000_000L);
    long reserves = 14_000_000_000_000_000L + r.nextInt(1_000_000) * 1_000_000L;
    long feeSS = r.nextInt(3) == 0 ? 0L : 1_000_000L + r.nextInt(500_000_000);
    return new Universe(stake, delegations, pools, modelPools, blocks, reserves, feeSS);
  }

  private static void assertUniverseMatches(long seed) {
    Universe u = universe(seed);
    long maxSupply = 45_000_000_000_000_000L;
    // The musashi constants: rho 3/1000, tau 1/5, a0 3/10, nOpt 150, f=0.05 (inv 20), 21600 slots.
    Ratio rho = Ratio.of(3, 1000);
    Ratio tau = Ratio.of(1, 5);
    Ratio a0 = Ratio.of(3, 10);
    long nOpt = 150;

    RewardsCalculator.Result got =
        RewardsCalculator.compute(
            new StakeSnapshot(u.stake(), u.delegations()),
            u.pools(),
            u.blocks(),
            new Pots(0L, u.reserves(), 999_999_999L /* live pot: MUST be ignored */),
            u.feeSS(),
            new RewardParams(rho, tau, a0, nOpt), // d = 0: the Babbage+ hardwired value
            20,
            21_600,
            maxSupply);

    SpecRewardModel.Update want =
        SpecRewardModel.compute(
            u.stake(),
            u.delegations(),
            u.modelPools(),
            u.blocks(),
            u.reserves(),
            u.feeSS(),
            SpecRewardModel.Frac.of(3, 1000),
            SpecRewardModel.Frac.of(1, 5),
            SpecRewardModel.Frac.of(3, 10),
            nOpt,
            SpecRewardModel.Frac.ZERO,
            20,
            21_600,
            maxSupply);

    assertEquals(want.deltaTreasury(), got.deltaTreasury(), "ΔT diverges at seed " + seed);
    assertEquals(
        want.deltaReservesOutflow(), got.deltaReserves(), "ΔR diverges at seed " + seed);
    assertEquals(want.feesConsumed(), got.feesConsumed(), "feesConsumed diverges at seed " + seed);
    // The full per-credential map, bit-exact — order-free comparison with a diff on failure.
    Map<Credential, Long> gotR = new HashMap<>(got.rewards());
    Map<Credential, Long> wantR = new HashMap<>(want.rewards());
    if (!wantR.equals(gotR)) {
      List<String> diff = new ArrayList<>();
      Set<Credential> all = new HashSet<>(wantR.keySet());
      all.addAll(gotR.keySet());
      for (Credential c : all) {
        Long w = wantR.get(c);
        Long g = gotR.get(c);
        if (!java.util.Objects.equals(w, g)) {
          diff.add(HEX.formatHex(c.hash()) + ": spec=" + w + " bean=" + g);
        }
      }
      throw new AssertionError("seed " + seed + " reward map diverges:\n  " + String.join("\n  ", diff));
    }
  }

  @Test
  @DisplayName("bean's reward update is bit-exact against the spec model over 250 random universes")
  void randomizedUniversesMatchBitExact() {
    for (long seed = 1; seed <= 250; seed++) {
      assertUniverseMatches(seed);
    }
  }

  /** The exact musashi shape: 46 pools, identical 1e12 delegations, one member each. */
  @Test
  @DisplayName("the musashi regime (46 near-equal pools) is bit-exact, per-pool")
  void musashiRegimeMatches() {
    Map<Credential, Long> stake = new HashMap<>();
    Map<Credential, byte[]> delegations = new HashMap<>();
    Map<String, PoolParameters> pools = new HashMap<>();
    Map<String, SpecRewardModel.Pool> modelPools = new HashMap<>();
    Map<String, Long> blocks = new HashMap<>();
    Random r = new Random(164);
    for (int p = 0; p < 46; p++) {
      byte[] poolId = filled(28, 1 + p);
      String poolHex = HEX.formatHex(poolId);
      Credential delegator = key(100 + p);
      Credential rewardAccount = key(200 + p);
      // identical faucet delegations + a few epochs of accrued reward-scale separation
      stake.put(delegator, 1_000_000_000_000L + r.nextInt(60) * 1_000_000_000L);
      delegations.put(delegator, poolId);
      pools.put(
          poolHex,
          new PoolParameters(
              0L, 170_000_000L, Ratio.ZERO, rewardAccount, List.of(), List.of(),
              Optional.empty(), Optional.empty(), Optional.empty()));
      modelPools.put(
          poolHex,
          new SpecRewardModel.Pool(
              170_000_000L, SpecRewardModel.Frac.ZERO, 0L, Set.of(), rewardAccount, poolId));
      blocks.put(poolHex, (long) (15 + r.nextInt(18))); // per-pool Poisson block luck
    }
    long reserves = 14_999_999_099_000_000L;
    long feeSS = 123_456_789L;
    RewardsCalculator.Result got =
        RewardsCalculator.compute(
            new StakeSnapshot(stake, delegations),
            pools,
            blocks,
            new Pots(0L, reserves, 777L),
            feeSS,
            new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 150),
            20,
            21_600,
            45_000_000_000_000_000L);
    SpecRewardModel.Update want =
        SpecRewardModel.compute(
            stake,
            delegations,
            modelPools,
            blocks,
            reserves,
            feeSS,
            SpecRewardModel.Frac.of(3, 1000),
            SpecRewardModel.Frac.of(1, 5),
            SpecRewardModel.Frac.of(3, 10),
            150,
            SpecRewardModel.Frac.ZERO,
            20,
            21_600,
            45_000_000_000_000_000L);
    assertEquals(want.rewards(), got.rewards(), "musashi-regime rewards must be bit-exact");
    assertEquals(want.deltaTreasury(), got.deltaTreasury());
    assertEquals(want.deltaReservesOutflow(), got.deltaReserves());
  }
}
