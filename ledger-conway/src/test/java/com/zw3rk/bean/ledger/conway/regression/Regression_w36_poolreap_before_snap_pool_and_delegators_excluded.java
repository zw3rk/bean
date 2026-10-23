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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolDelegation;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRetirement;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Finding 1, test 2 — the LARGEST of the three genuine differences. Under {@code
 * prototype-2026w36} the mark frozen at a reap boundary carries NEITHER the reaped pool's entry NOR
 * its delegators' stake, so a surviving pool's σ uses the smaller denominator one epoch earlier
 * than Conway.
 *
 * <p>Both halves of Shelley's POOLREAP feed SNAP: {@code removeStakePoolDelegations (delegsToClear
 * cs retired)} and the removal of the pool from {@code psStakePools} ({@code
 * Shelley/Rules/PoolReap.hs:221-224}). SNAP's {@code resolveInstantStake} keeps only registered AND
 * delegated credentials ({@code State/Stake.hs:220-247}), and {@code ssTotalActiveStake} is their
 * sum ({@code State/SnapShots.hs:459-480}) — the denominator of every pool's {@code spssStakeRatio}
 * ({@code :222}), i.e. of the σ the Praos threshold {@code 1 − (1 − f)^σ} uses. The frozen pool set
 * is separately authoritative for {@code nesPd} and therefore for the Leios committee roster
 * ({@code resetStakePoolsSnapShot}, {@code :496-508}).
 *
 * <p>At {@code 1587f21a} Dijkstra's own EPOCH hands SNAP the post-POOLREAP state ({@code
 * Dijkstra/Rules/Epoch.hs:169,234-236}); Conway hands it the pre-POOLREAP one ({@code
 * Conway/Rules/Epoch.hs:289}). The Conway-order pins for this same scenario live in {@code
 * Regression_156_poolreap_orphaned_delegation_sigma_total} and {@code
 * Regression_156_snapshot_frozen_pool_set_keeps_sigma} and must stay green untouched.
 */
final class Regression_w36_poolreap_before_snap_pool_and_delegators_excluded {

  private static final long LIVE_STAKE = 700L;
  private static final long DYING_STAKE = 300L;
  private static final long SEED_EPOCH = 300L;
  private static final long RETIRE_EPOCH = 301L;

  private static final byte[] LIVE = filled(28, 0xE1);
  private static final byte[] DYING = filled(28, 0xE2);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    a[0] = 0x00;
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  private static Transaction produce(int txByte, int stakeByte, long coin) {
    return new Transaction(
        filled(32, txByte),
        List.of(),
        List.of(new Transaction.Output(baseAddress(stakeByte), Transaction.Value.ada(coin))),
        0L);
  }

  private static PoolParameters pp(int rewardAcctByte) {
    return new PoolParameters(
        1_000L, 340L, Ratio.of(1, 50), key(rewardAcctByte), List.of(key(0x77)));
  }

  /**
   * LIVE with delegator 0xA1 (700) and DYING with delegator 0xA2 (300), both registered at {@link
   * #SEED_EPOCH}, DYING retiring entering {@link #RETIRE_EPOCH}. No pool deposit is seeded, so the
   * only stake movement at the boundary is the reap itself and the arithmetic stays exact.
   */
  private static LedgerState scenario(LeiosPrototype prototype) {
    LedgerState s = new LedgerState();
    s.setLeiosPrototype(prototype);
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(key(0xA1), key(0xA2)),
            List.of(),
            List.of(
                new PoolRegistration(LIVE, filled(32, 0xEA), pp(0x95)),
                new PoolRegistration(DYING, filled(32, 0xEB), pp(0x96))),
            List.of()));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(key(0xA1), LIVE), new PoolDelegation(key(0xA2), DYING)),
            List.of(),
            List.of(),
            List.of(),
            List.of()));
    s.applyTransaction(produce(0x21, 0xA1, LIVE_STAKE));
    s.applyTransaction(produce(0x22, 0xA2, DYING_STAKE));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, SEED_EPOCH);
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRetirement(DYING, RETIRE_EPOCH))));
    return s;
  }

  private static long sigmaNumerator(PoolDistribution pd, byte[] poolId) {
    return pd.pools().stream()
        .filter(p -> Arrays.equals(p.poolId(), poolId))
        .mapToLong(PoolDistribution.PoolStake::stakeNumerator)
        .findFirst()
        .orElse(0L);
  }

  /**
   * (+) w36: the boundary's own mark has already lost the pool and its delegator, so the surviving
   * pool reads 700/700 instead of 700/1000 — a 30 % correction to its leader threshold, one epoch
   * earlier than Conway applies it.
   */
  @Test
  void aW36MarkFrozenAtTheReapBoundaryExcludesThePoolAndItsDelegators() {
    LedgerState s = scenario(LeiosPrototype.W36);

    s.tickEpoch(); // 300 -> 301: POOLREAP, THEN SNAP

    PoolDistribution governing = s.poolDistributionForEpoch(RETIRE_EPOCH + 1).orElseThrow();
    assertEquals(
        LIVE_STAKE,
        governing.totalActiveStake(),
        "the reaped pool's delegator left ActiveStake before the freeze, so it is out of the σ"
            + " denominator at this very boundary (PoolReap.hs:221 before Epoch.hs:234 SNAP)");
    assertEquals(
        LIVE_STAKE, sigmaNumerator(governing, LIVE), "the surviving pool keeps its own stake");
    assertEquals(
        0L,
        sigmaNumerator(governing, DYING),
        "the reaped pool is gone from the frozen pool set, so it has no nesPd entry — and no"
            + " Leios committee seat — in the epoch this mark governs");
    assertEquals(1, governing.pools().size(), "exactly one pool remains in the distribution");
    assertTrue(
        s.stakeSnapshots().orElseThrow().mark().poolVrfs().size() == 1,
        "the frozen pool set (ssStakePoolsSnapShot) itself dropped the reaped pool");
  }

  /**
   * (−) w35 companion: Conway freezes first, so the same boundary's mark still counts both. Only
   * the NEXT mark drops them. Gating, not a global reorder.
   */
  @Test
  void aW35MarkFrozenAtTheReapBoundaryStillCountsBoth() {
    LedgerState s = scenario(LeiosPrototype.NONE);

    s.tickEpoch(); // 300 -> 301: SNAP, THEN POOLREAP

    PoolDistribution governing = s.poolDistributionForEpoch(RETIRE_EPOCH + 1).orElseThrow();
    assertEquals(
        LIVE_STAKE + DYING_STAKE,
        governing.totalActiveStake(),
        "Conway's SNAP precedes POOLREAP: the delegator is still active stake here");
    assertEquals(
        DYING_STAKE,
        sigmaNumerator(governing, DYING),
        "and the frozen pool set still carries the retiring pool");

    s.tickEpoch(); // 301 -> 302: the first post-reap mark
    assertEquals(
        LIVE_STAKE,
        s.poolDistributionForEpoch(RETIRE_EPOCH + 2).orElseThrow().totalActiveStake(),
        "under w35 the denominator correction arrives exactly one mark later than under w36");
  }
}
