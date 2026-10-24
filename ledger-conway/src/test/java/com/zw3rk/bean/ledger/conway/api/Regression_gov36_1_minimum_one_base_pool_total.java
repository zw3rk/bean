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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.LiveRatifyInputs;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeSnapshots;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * GOV36-1: the live SPO tally preserves the snapshot minimum-1 base pool total ({@link
 * StakeSnapshots#totalActiveStake}). When every pool has 0 base active stake but proposal deposits
 * D &gt; 0 ride on them, the total is D + 1, not D. The ({@code -}) tests cover the zero-base case
 * through {@link LiveRatifyInputs#assemble} and the frozen-pulser recompute; the ({@code +}) tests
 * pin the neighbours (no deposits, positive base, off-distribution deposits).
 */
final class Regression_gov36_1_minimum_one_base_pool_total {

  private static final Credential POOL_X = key(0xE1);
  private static final Credential POOL_Y = key(0xE2);
  private static final Credential PROPOSER = key(0x11);
  private static final Credential OUTSIDER = key(0x77);
  private static final long DEPOSIT = 1_000_000L;

  private static Credential key(int b) {
    byte[] hash = new byte[28];
    Arrays.fill(hash, (byte) b);
    return Credential.keyHash(hash);
  }

  private static LiveRatifyInputs.PulserLedger ledger(
      Map<Credential, Long> deposits, Map<Credential, Credential> poolOf) {
    return new LiveRatifyInputs.PulserLedger() {
      @Override
      public Map<Credential, Long> proposalDeposits() {
        return deposits;
      }

      @Override
      public Optional<Credential> stakePoolOf(Credential account) {
        return Optional.ofNullable(poolOf.get(account));
      }

      @Override
      public Optional<Credential> rewardAccountOf(Credential pool) {
        return Optional.empty();
      }
    };
  }

  private static Inputs assemble(
      Map<Credential, Long> pools, LiveRatifyInputs.PulserLedger ledger) {
    return LiveRatifyInputs.assemble(
        VoteDelegationState.EMPTY,
        c -> 0L,
        pools,
        ledger,
        c -> false,
        new CommitteeState(List.of(), Ratio.ZERO, false, false),
        id -> 0L,
        0L);
  }

  private static Map<Credential, Long> pools(long x, long y) {
    Map<Credential, Long> pools = new LinkedHashMap<>();
    pools.put(POOL_X, x);
    pools.put(POOL_Y, y);
    return pools;
  }

  // ---- (-) zero base + deposits -----------------------------------------------------------

  @Test
  void zeroBasePoolsWithDepositsTotalDepositsPlusOne() {
    Inputs in =
        assemble(pools(0L, 0L), ledger(Map.of(PROPOSER, DEPOSIT), Map.of(PROPOSER, POOL_X)));
    assertEquals(DEPOSIT + 1L, in.totalActiveStake(), "base 0 with D > 0 ratifies over D + 1");
  }

  @Test
  void frozenRecomputeAddsOneWhenBaseIsZero() {
    assertEquals(
        DEPOSIT + 1L,
        LedgerAccountingGovernanceState.totalSpoStakeWithMinimumBase(DEPOSIT, DEPOSIT));
  }

  // ---- (+) the valid neighbours ------------------------------------------------------------

  @Test
  void zeroBaseWithoutDepositsTotalsZero() {
    Inputs in = assemble(pools(0L, 0L), ledger(Map.of(), Map.of()));
    assertEquals(0L, in.totalActiveStake(), "no deposits: the total stays 0");
    assertEquals(0L, LedgerAccountingGovernanceState.totalSpoStakeWithMinimumBase(0L, 0L));
  }

  @Test
  void positiveBaseWithDepositsTotalsTheirSum() {
    Inputs in =
        assemble(pools(5L, 0L), ledger(Map.of(PROPOSER, DEPOSIT), Map.of(PROPOSER, POOL_X)));
    assertEquals(5L + DEPOSIT, in.totalActiveStake(), "positive base: no minimum-1 top-up");
    assertEquals(
        5L + DEPOSIT,
        LedgerAccountingGovernanceState.totalSpoStakeWithMinimumBase(5L + DEPOSIT, DEPOSIT));
  }

  @Test
  void depositsOutsideTheDistributionDoNotCount() {
    Inputs in = assemble(pools(0L, 0L), ledger(Map.of(OUTSIDER, DEPOSIT), Map.of()));
    assertEquals(0L, in.totalActiveStake(), "off-distribution deposits change nothing");
  }
}
