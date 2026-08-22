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
package com.zw3rk.bean.consensus.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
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
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * σ-7a: constructing the LIVE tracker retires the decentralisation parameter, whatever the genesis
 * JSON said.
 *
 * <p>The live follow path parses only Babbage-and-later blocks, and from Babbage cardano-ledger
 * REMOVES {@code d} at the pparams level — the getter is hardwired {@code ppDG = to (const
 * minBound)} ({@code Conway/PParams.hs:855}, {@code Dijkstra/PParams.hs:417}). musashi's
 * shelley-genesis carries {@code decentralisationParam = 1} (a {@code create-testnet-data}
 * default); bean seeded that into {@link RewardParams} and never updated it, so {@code d ≥ 0.8}
 * forced η = 1 and apparent-performance = 1 for EVERY pool ({@code Rewards.efficiency} /
 * {@code apparentPerformance}) — two equal-stake pools with different block luck earned IDENTICAL
 * rewards, erasing exactly the per-pool variance that orders a 46-near-equal-pool committee. bean's
 * seat table permuted against the network's and every own vote/cert bit named the wrong seat.
 *
 * <p>The offline {@code GenesisStakingReplay} replays pre-Babbage epochs by driving {@link
 * LedgerState} directly — never through the tracker — and manages {@code d} itself; the constructor
 * retirement this test pins does not touch it.
 */
final class Regression_sigma7_decentralisation_retired_on_the_live_tracker {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static PoolParameters params(Credential rewardAccount) {
    return new PoolParameters(
        0L, 170_000_000L, Ratio.ZERO, rewardAccount, List.of(), List.of(),
        Optional.empty(), Optional.empty(), Optional.empty());
  }

  /** Two equal-stake pools; only their block luck differs (3 vs 27 of 30). */
  private static LedgerState musashiLike() {
    LedgerState s = new LedgerState();
    byte[] poolA = filled(28, 0xA1);
    byte[] poolB = filled(28, 0xB2);
    Map<Credential, Long> stake =
        Map.of(key(1), 1_000_000_000_000L, key(2), 1_000_000_000_000L);
    Map<Credential, byte[]> delegations = Map.of(key(1), poolA, key(2), poolB);
    StakeSnapshot snap = new StakeSnapshot(stake, delegations);
    s.seedSnapshots(snap, snap, snap, 3L);
    s.seedPots(new Pots(0L, 14_999_999_099_000_000L, 0L));
    // The musashi genesis seed: d = 1 — the un-retired parameter this regression is about.
    s.seedRewardParams(
        new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 150, Ratio.ONE));
    s.seedPoolParams(
        Map.of(
            HEX.formatHex(poolA), params(key(11)),
            HEX.formatHex(poolB), params(key(12))));
    s.seedBlocksPrevEpoch(Map.of(HEX.formatHex(poolA), 3L, HEX.formatHex(poolB), 27L));
    return s;
  }

  @Test
  @DisplayName("(-) building the live tracker zeroes d: block luck differentiates equal-stake pools")
  void trackerRetiresD() {
    LedgerState s = musashiLike();

    // Precondition — the raw genesis seed really is the broken regime: with d = 1 un-retired,
    // η and apparent performance are forced to 1 and BOTH pools earn identical rewards despite
    // 3-vs-27 block luck. This is the live musashi defect, reproduced.
    RewardsCalculator.Result broken =
        s.computeRewardUpdate(20, 21_600, 45_000_000_000_000_000L).orElseThrow();
    long brokenA = broken.rewards().getOrDefault(key(11), 0L);
    long brokenB = broken.rewards().getOrDefault(key(12), 0L);
    assertEquals(
        brokenA, brokenB, "precondition: un-retired d = 1 pays equal rewards to unequal block luck");
    assertTrue(brokenA > 0, "precondition: rewards flow at all");

    // THE FIX: the live tracker's constructor retires d (ppDG = const minBound from Babbage on).
    new LedgerStateTracker(s, null, 20, 21_600, 45_000_000_000_000_000L);

    RewardsCalculator.Result fixed =
        s.computeRewardUpdate(20, 21_600, 45_000_000_000_000_000L).orElseThrow();
    long fixedA = fixed.rewards().getOrDefault(key(11), 0L);
    long fixedB = fixed.rewards().getOrDefault(key(12), 0L);
    assertNotEquals(
        fixedA, fixedB,
        "with d retired, apparent performance = β/σA differentiates 3-vs-27 block luck");
    assertTrue(
        fixedB > fixedA,
        "the pool with 9× the blocks earns more: " + fixedA + " vs " + fixedB);
  }
}
