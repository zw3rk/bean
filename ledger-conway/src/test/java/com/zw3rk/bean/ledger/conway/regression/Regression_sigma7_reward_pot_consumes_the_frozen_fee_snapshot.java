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

import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.RewardsCalculator;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * σ-7b: the epoch reward pot consumes the fee snapshot FROZEN at the previous boundary — upstream's
 * {@code ssFee}, recorded by SNAP right after the reward update debited the pot ({@code
 * Snap.hs:96-102}, {@code rPot = ssFee <> deltaR1} at {@code PulsingReward.hs:139}, {@code deltaF =
 * -feesSS} applied as {@code fees += deltaF} at {@code IncrementalStake.hs:126}).
 *
 * <p>bean consumed the LIVE pot at the boundary and then zeroed it: every epoch's reward pot was
 * paid the fees of the epoch that had just ended — one epoch of fees too early, permanently — and
 * the pot never carried the residue upstream leaves in it. On a chain with steady tx/EB traffic
 * (musashi) that perturbs every epoch's R and, through the per-pool split, every pool's accrued
 * rewards — which on a 46-near-equal-pool net is exactly the seat order (σ-7).
 *
 * <p>The timeline this pins, from genesis (feeSS₀ = 0):
 *
 * <pre>
 *   epoch 0 accrues f0   boundary→1: RU consumes 0    pot: f0        freeze feeSS := f0
 *   epoch 1 accrues f1   boundary→2: RU consumes f0   pot: f1        freeze feeSS := f1
 *   epoch 2 accrues f2   boundary→3: RU consumes f1   pot: f2        freeze feeSS := f2
 * </pre>
 */
final class Regression_sigma7_reward_pot_consumes_the_frozen_fee_snapshot {

  private static final long F0 = 111_000_000L;
  private static final long F1 = 222_000_000L;
  private static final long F2 = 333_000_000L;

  private static LedgerState genesisLike() {
    LedgerState s = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, 0L);
    s.seedPots(new Pots(0L, 14_999_999_099_000_000L, 0L)); // genesis: fee pot AND feeSS both 0
    s.seedRewardParams(new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 150));
    return s;
  }

  /** One boundary, driven exactly like LedgerStateTracker.advanceEpochTo. */
  private static RewardsCalculator.Result tick(LedgerState s) {
    Optional<RewardsCalculator.Result> u = s.computeRewardUpdate(20, 21_600, 45_000_000_000_000_000L);
    s.tickEpoch(u.orElse(null));
    return u.orElseThrow();
  }

  @Test
  @DisplayName("(-) the RU at the boundary into e+1 consumes fees(e-1), never fees(e)")
  void rewardPotConsumesTheFrozenSnapshot() {
    LedgerState s = genesisLike();

    s.accrueFees(F0); // epoch 0's fees
    RewardsCalculator.Result r1 = tick(s);
    assertEquals(0L, r1.feesConsumed(), "genesis feeSS is empty: the first RU consumes NO fees");
    assertEquals(
        F0,
        s.pots().orElseThrow().fees(),
        "the pot must CARRY epoch 0's fees (upstream debits by feesSS, it never zeroes)");
    assertEquals(F0, s.rewardFeeSnapshot(), "SNAP froze feeSS := f0 with the mark");

    s.accrueFees(F1); // epoch 1's fees; pot now f0 + f1
    RewardsCalculator.Result r2 = tick(s);
    assertEquals(F0, r2.feesConsumed(), "the second RU consumes exactly f0 — one epoch behind");
    assertEquals(F1, s.pots().orElseThrow().fees(), "residue: epoch 1's fees stay for the next RU");
    assertEquals(F1, s.rewardFeeSnapshot());

    s.accrueFees(F2);
    RewardsCalculator.Result r3 = tick(s);
    assertEquals(F1, r3.feesConsumed());
    assertEquals(F2, s.pots().orElseThrow().fees());
    assertEquals(F2, s.rewardFeeSnapshot());
  }

  /** (+) conservation still holds with the frozen-fee debit: ΔR + feesConsumed == ΔT + Σ rewards. */
  @Test
  @DisplayName("(+) pot conservation holds under the frozen-fee debit")
  void conservationHolds() {
    LedgerState s = genesisLike();
    s.accrueFees(F0);
    tick(s);
    s.accrueFees(F1);
    RewardsCalculator.Result r = tick(s);
    long paid = r.rewards().values().stream().mapToLong(Long::longValue).sum();
    assertEquals(
        r.deltaTreasury() + paid,
        r.deltaReserves() + r.feesConsumed(),
        "deltaReserves + feesConsumed == deltaTreasury + Σ rewards (NewEpoch.hs:204-206)");
  }
}
