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
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * L-CERT-SEATS (WS83, follow-up to WP12): a stake pool registered with NO delegator at all must
 * still be a Leios committee candidate, at stake 0 — cardano-ledger {@code d93c6546}'s {@code
 * leiosCandidates (ssStakePoolsSnapShot msSnapShot)} has no delegator filter ({@code
 * State/SnapShots.hs:506-516,600-605,619-631}), unlike {@code calculatePoolDistr'}'s {@code guard
 * (spssNumDelegators spss > 0)} ({@code :654}), the source of {@code nesPd} ({@link
 * LedgerState#poolDistributionForEpoch}).
 *
 * <p>{@code Regression_wp12_committee_distribution_nespd_alignment} pins the adjacent case — a pool
 * WITH a delegator whose stake sums to zero — kept by both distributions (upstream's {@code
 * spssNumDelegators > 0} guard only counts delegators, not stake). This regression is the pool
 * upstream and bean's {@code nesPd} disagree on: zero delegators. Before WS83 bean never built this
 * pool into ANY distribution; the real magic-164 epoch-30 data showed 4 such pools, and bean's
 * Leios committee (built from {@code nesPd}'s shape) rejected 191 of that epoch's 196 real
 * certificates as a result (WS72/WS83 reports).
 */
final class Regression_lcertseats_zero_delegator_pool_seated {

  // cardano-node 12.0.0 (#6381) changed this candidate rule under V12_0 (see
  // Regression_node12_committee_from_pooldistr); this regression pins the W51A/11.3 rule, so it
  // arms W51A explicitly instead of relying on the unarmed NONE state.
  @BeforeEach
  void armW51a() {
    LeiosPrototype.arm(LeiosPrototype.W51A);
  }

  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
  }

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

  private LedgerState poolAWithDelegationAndPoolZWithNone(byte[] poolA, byte[] poolZ) {
    LedgerState s = new LedgerState();
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(key(0x11), poolA)),
            List.of(key(0x11)),
            List.of(),
            List.of(
                new PoolRegistration(poolA, filled(32, 0x1A), poolParams(0x91)),
                new PoolRegistration(poolZ, filled(32, 0x1C), poolParams(0x93))),
            List.of()));
    s.seedUtxo(new Transaction.Input(filled(32, 0xA0), 0), baseAddress(0x11), 700L);
    s.seedSnapshots(EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, 100L);
    s.tickEpoch();
    s.tickEpoch();
    return s;
  }

  @Test
  @DisplayName("(-) nesPd correctly excludes a pool with no delegator at all (keep this)")
  void poolDistributionForEpochExcludesTheZeroDelegatorPool() {
    byte[] poolA = filled(28, 0xAA);
    byte[] poolZ = filled(28, 0x0B);
    LedgerState s = poolAWithDelegationAndPoolZWithNone(poolA, poolZ);
    assertTrue(s.isPoolRegistered(java.util.HexFormat.of().formatHex(poolZ)), "Z is registered");

    PoolDistribution nesPd = s.poolDistributionForEpoch(102L).orElseThrow();

    assertEquals(
        Optional.empty(),
        stakeOf(nesPd, poolZ),
        "calculatePoolDistr' guards spssNumDelegators > 0 (SnapShots.hs:654) — nesPd/VRF leader"
            + " election must keep excluding a pool with no delegator");
    assertEquals(Optional.of(700L), stakeOf(nesPd, poolA));
  }

  @Test
  @DisplayName("(+) L-CERT-SEATS: the Leios candidate distribution seats it at stake 0")
  void leiosCommitteeDistributionSeatsTheZeroDelegatorPoolAtStakeZero() {
    byte[] poolA = filled(28, 0xAA);
    byte[] poolZ = filled(28, 0x0B);
    LedgerState s = poolAWithDelegationAndPoolZWithNone(poolA, poolZ);

    PoolDistribution leiosCandidates = s.leiosCommitteeDistributionForEpoch(102L).orElseThrow();

    assertEquals(
        Optional.of(0L),
        stakeOf(leiosCandidates, poolZ),
        "leiosCandidates (ssStakePoolsSnapShot ...) has no delegator filter"
            + " (SnapShots.hs:600-605,619-631) — Z must be seated, last, at weight 0");
    assertEquals(Optional.of(700L), stakeOf(leiosCandidates, poolA));
    assertEquals(
        700L,
        leiosCandidates.totalActiveStake(),
        "the quorum denominator is unaffected by the zero-stake candidate");
  }
}
