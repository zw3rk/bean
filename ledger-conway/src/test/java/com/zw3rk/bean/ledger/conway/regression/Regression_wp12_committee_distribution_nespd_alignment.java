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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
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
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression (WP12, live cert blocker 2026-07-15) — the distribution feeding the Leios committee
 * must mirror upstream {@code nesPd} EXACTLY. The pinned semantics ({@code calculatePoolDistr'},
 * cl-leios {@code Cardano/Ledger/State/SnapShots.hs}; {@code nesPd} assignment in {@code
 * Rules/NewEpoch.hs}):
 *
 * <ul>
 *   <li>{@code nesPd} for epoch E = the pool distribution of the <b>set</b> snapshot — computed
 *       from the snapshot's OWN frozen pool set ({@code ssStakePoolsSnapShot}), NOT the current
 *       registration state. A pool that <b>retires after the snapshot froze</b> keeps its {@code
 *       nesPd} entry (and its committee seat) for the epochs its snapshot still governs.
 *   <li>a pool with ≥1 delegator in the snapshot is included <b>even at stake 0</b> ({@code
 *       spssNumDelegators > 0}; the live magic-164 seat 0 carries {@code active_stake = 0}).
 * </ul>
 *
 * <p>Bean's {@code StakeSnapshots.distributionOf} instead filtered by the <b>current</b> {@code
 * registeredPools} map — so a retirement (reaped at the boundary, or folded mid-epoch) silently
 * unseated the pool from bean's committee while the network kept it seated, shifting every
 * positional {@code voter_id} above it (the live 38-vs-41 divergence class that kept {@code certs
 * ready=0} chain-wide).
 */
final class Regression_wp12_committee_distribution_nespd_alignment {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  /** A CIP-19 base address (testnet): header 0x00 ‖ 28 payment ‖ 28 stake. */
  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  private static PoolParameters poolParams(int rewardAcctByte) {
    return new PoolParameters(
        1_000L, 340L, Ratio.of(1, 50), key(rewardAcctByte), List.of(key(0x77)));
  }

  private static final StakeSnapshot EMPTY_SNAPSHOT = new StakeSnapshot(Map.of(), Map.of());

  private static Optional<Long> stakeOf(PoolDistribution pd, byte[] poolId) {
    for (PoolDistribution.PoolStake p : pd.pools()) {
      if (Arrays.equals(p.poolId(), poolId)) {
        return Optional.of(p.totalStake());
      }
    }
    return Optional.empty();
  }

  /**
   * The live divergence class: a pool that retires AFTER the governing snapshot froze must stay in
   * {@code poolDistributionForEpoch} for the epochs that snapshot governs (upstream keeps its
   * {@code nesPd} entry — the snapshot's own frozen pool set is the filter, never the current
   * registration map).
   */
  @Test
  void poolRetiringAfterTheFreezeStaysInTheGoverningDistribution() {
    LedgerState s = new LedgerState();
    byte[] poolA = filled(28, 0xAA);
    byte[] poolB = filled(28, 0xBB);
    // Register A and B, delegate a funded credential to each.
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(key(0x11), poolA), new PoolDelegation(key(0x22), poolB)),
            List.of(key(0x11), key(0x22)),
            List.of(),
            List.of(
                new PoolRegistration(poolA, filled(32, 0x1A), poolParams(0x91)),
                new PoolRegistration(poolB, filled(32, 0x1B), poolParams(0x92))),
            List.of()));
    s.seedUtxo(new Transaction.Input(filled(32, 0xA0), 0), baseAddress(0x11), 700L);
    s.seedUtxo(new Transaction.Input(filled(32, 0xA1), 0), baseAddress(0x22), 300L);
    s.seedSnapshots(EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, 100L);

    // Boundary 100→101 freezes the live mark (A:700, B:300, both registered at freeze time).
    s.tickEpoch();
    // B retires at epoch 102: the retirement is reaped when 102 starts — but the snapshot frozen
    // at the 100→101 boundary governs epoch 102 (it rotates to `set` below).
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(), List.of(), List.of(), List.of(), List.of(new PoolRetirement(poolB, 102L))));
    // Boundary 101→102: the 100→101 mark becomes the set; B is reaped from the live registry.
    s.tickEpoch();
    assertFalse(s.isPoolRegistered(HexFormat.of().formatHex(poolB)), "B is retired/reaped live");

    Optional<PoolDistribution> pd = s.poolDistributionForEpoch(102L);
    assertTrue(pd.isPresent());
    assertEquals(
        Optional.of(300L),
        stakeOf(pd.get(), poolB),
        "nesPd keeps the retired pool for the epochs its frozen snapshot governs — dropping it"
            + " unseats a committee member and shifts every voter_id above it (WP12)");
    assertEquals(Optional.of(700L), stakeOf(pd.get(), poolA));
    assertEquals(1000L, pd.get().totalActiveStake(), "the denominator counts both");
  }

  /**
   * The seat-0 class: a delegated credential with ZERO stake still creates the pool's nesPd entry
   * ({@code spssNumDelegators > 0}, stake 0 — the live magic-164 seat 0, {@code active_stake=0}).
   */
  @Test
  void zeroStakeDelegatedPoolKeepsItsDistributionEntry() {
    LedgerState s = new LedgerState();
    byte[] poolA = filled(28, 0xAA);
    byte[] poolZ = filled(28, 0x0B);
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(key(0x11), poolA), new PoolDelegation(key(0x33), poolZ)),
            List.of(key(0x11), key(0x33)),
            List.of(),
            List.of(
                new PoolRegistration(poolA, filled(32, 0x1A), poolParams(0x91)),
                new PoolRegistration(poolZ, filled(32, 0x1C), poolParams(0x93))),
            List.of()));
    s.seedUtxo(new Transaction.Input(filled(32, 0xA0), 0), baseAddress(0x11), 700L);
    // key(0x33) holds NO utxo stake — poolZ's snapshot aggregate is 0, its delegator count is 1.
    s.seedSnapshots(EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, 100L);
    s.tickEpoch();
    s.tickEpoch();

    PoolDistribution pd = s.poolDistributionForEpoch(102L).orElseThrow();
    assertEquals(
        Optional.of(0L),
        stakeOf(pd, poolZ),
        "a delegated-but-zero-stake pool keeps its nesPd entry (the live seat-0 class)");
  }
}
