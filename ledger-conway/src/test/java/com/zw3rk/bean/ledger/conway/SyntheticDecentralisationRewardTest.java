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

import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Task #20 — the per-epoch <b>decentralisation parameter {@code d}</b> feed into the reward
 * calculation. {@link LedgerState#setDecentralisation} replaces only {@code d} of the seeded reward
 * params, so {@link LedgerState#computeRewardUpdate} applies the correct {@code (1 − d)} factor per
 * epoch instead of a single frozen genesis {@code d}. Synthetic ground truth: a scenario with one
 * registered pool that made a block but holds no delegated stake — so no pool/member rewards are
 * paid ({@code totalRewardsPaid = 0}) and the boundary's {@code deltaTreasury} reduces to {@code
 * floor(τ · incentives)}, with {@code incentives = floor(min(1, η) · ρ · reserves)} and {@code η}
 * the only {@code d}-dependent term. Every value is hand-computable; no oracle.
 *
 * <p>Constants: {@code epochLength = 100}, {@code slotCoeffInverse = 20} (f = 0.05) ⇒ {@code
 * f·epochLength = 5}; {@code reserves = 1e9}, {@code ρ = 1/10}, {@code τ = 1/5}; one block made.
 * {@code expectedBlocks = floor((1 − d)·5)}, {@code η = 1/expectedBlocks} (capped at 1 when {@code
 * d ≥ 4/5}). The FORMULA is not modified here — only which {@code d} it sees.
 */
final class SyntheticDecentralisationRewardTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final long RESERVES = 1_000_000_000L;
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final long EPOCH_LENGTH = 100L;
  private static final long SLOT_COEFF_INVERSE = 20L; // f = 0.05 ⇒ f·epochLength = 5
  private static final Ratio RHO = Ratio.of(1, 10);
  private static final Ratio TAU = Ratio.of(1, 5);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static final byte[] POOL_A = filled(28, 0xAA);
  private static final String POOL_A_HEX = HEX.formatHex(POOL_A);

  /** A pool with a pledge it cannot meet (no owner stake) — earns 0, so it pays no rewards. */
  private static PoolParameters pp() {
    return new PoolParameters(
        1_000L, 340L, Ratio.of(1, 50), key(0x91), java.util.List.of(key(0x77)));
  }

  /**
   * A ledger seeded for a reward calc with decentralisation {@code d}; one block, no pool stake.
   */
  private static LedgerState seededLedger(Ratio d) {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 100L);
    ls.seedPots(new Pots(0L, RESERVES, 0L));
    ls.seedRewardParams(new RewardParams(RHO, TAU, Ratio.ZERO, 1L, d)); // a0 = 0, nOpt = 1
    ls.seedPoolParams(Map.of(POOL_A_HEX, pp()));
    ls.seedBlocksPrevEpoch(Map.of(POOL_A_HEX, 1L)); // one block made last epoch (nesBprev)
    return ls;
  }

  private static long deltaTreasury(LedgerState ls) {
    return ls.computeRewardUpdate(SLOT_COEFF_INVERSE, EPOCH_LENGTH, MAX_SUPPLY)
        .orElseThrow()
        .deltaTreasury();
  }

  @Test
  void efficiencyScalesWithOneMinusD() {
    // η = blocksMade / floor((1 − d)·f·epochLength); pinned directly (the (1 − d) factor).
    assertEquals(
        Ratio.of(1, 5), Rewards.efficiency(1, SLOT_COEFF_INVERSE, EPOCH_LENGTH, Ratio.ZERO));
    assertEquals(
        Ratio.of(1, 2), Rewards.efficiency(1, SLOT_COEFF_INVERSE, EPOCH_LENGTH, Ratio.of(3, 5)));
    assertEquals(
        Ratio.ONE,
        Rewards.efficiency(1, SLOT_COEFF_INVERSE, EPOCH_LENGTH, Ratio.of(4, 5)),
        "d ≥ 0.8 forces η = 1 (the decentralization cap)");
  }

  @Test
  void computeRewardUpdateUsesTheSeededD() {
    // No setDecentralisation call ⇒ the seeded d is used unchanged (the prior behaviour).
    // d = 0: incentives = floor((1/5)·(1/10)·1e9) = 2e7; deltaTreasury = floor((1/5)·2e7) = 4e6.
    assertEquals(4_000_000L, deltaTreasury(seededLedger(Ratio.ZERO)), "seeded d = 0");
    // d = 3/5: incentives = floor((1/2)·(1/10)·1e9) = 5e7; deltaTreasury = 1e7.
    assertEquals(10_000_000L, deltaTreasury(seededLedger(Ratio.of(3, 5))), "seeded d = 3/5");
  }

  @Test
  void setDecentralisationThreadsTheNewDIntoTheRewardCalc() {
    LedgerState ls = seededLedger(Ratio.ZERO); // seeded d = 0
    assertEquals(4_000_000L, deltaTreasury(ls), "at the seeded d = 0");

    ls.setDecentralisation(Ratio.of(3, 5)); // η = 1/2 ⇒ incentives 5e7 ⇒ deltaTreasury 1e7
    assertEquals(10_000_000L, deltaTreasury(ls), "after d ← 3/5");

    ls.setDecentralisation(Ratio.of(4, 5)); // cap: η = 1 ⇒ incentives 1e8 ⇒ deltaTreasury 2e7
    assertEquals(20_000_000L, deltaTreasury(ls), "after d ← 4/5 (cap)");

    ls.setDecentralisation(Ratio.ONE); // d ≥ 0.8 ⇒ still capped at η = 1
    assertEquals(20_000_000L, deltaTreasury(ls), "after d ← 1 (still capped)");
  }

  @Test
  void setDecentralisationIsANoOpWithoutSeededRewardParams() {
    // A fresh ledger (no seedRewardParams) has no params to refine — the setter must not throw and
    // the reward calc stays inert (empty), so a σ-rotation-only projection is unaffected.
    LedgerState ls = new LedgerState();
    ls.setDecentralisation(Ratio.ONE); // no-op, no exception
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L);
    ls.seedPots(new Pots(0L, RESERVES, 0L));
    assertTrue(
        ls.computeRewardUpdate(SLOT_COEFF_INVERSE, EPOCH_LENGTH, MAX_SUPPLY).isEmpty(),
        "no reward params ⇒ no reward update");
  }
}
