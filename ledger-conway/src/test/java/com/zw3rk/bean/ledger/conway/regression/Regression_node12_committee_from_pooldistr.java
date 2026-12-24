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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * cardano-node 12.0.0 / cardano-ledger #6381: the Leios committee is selected from the {@code
 * PoolDistr} — only pools with at least one delegator are candidates. The two generations must
 * coexist in one build: {@link LeiosPrototype#W51A} (live Musashi on cardano-node 11.3.0) seats a
 * zero-delegator pool at stake 0 exactly as {@code Regression_lcertseats_zero_delegator_pool_seated}
 * pins, while {@link LeiosPrototype#V12_0} excludes it — 12.0.0 rejects the 11.3 committee with
 * {@code LeiosCertMalformedSigners}, so neither rule may leak into the other's process. A pool
 * WITH a delegator whose stake sums to zero stays a candidate under both (the {@code
 * spssNumDelegators > 0} guard counts delegators, not stake).
 */
final class Regression_node12_committee_from_pooldistr {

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

  /** Pool A delegated-to (700), pool Z registered with no delegator, pool E delegated-to at 0. */
  private LedgerState threePools(byte[] poolA, byte[] poolZ, byte[] poolE) {
    LedgerState s = new LedgerState();
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(key(0x11), poolA), new PoolDelegation(key(0x22), poolE)),
            List.of(key(0x11), key(0x22)),
            List.of(),
            List.of(
                new PoolRegistration(poolA, filled(32, 0x1A), poolParams(0x91)),
                new PoolRegistration(poolZ, filled(32, 0x1C), poolParams(0x93)),
                new PoolRegistration(poolE, filled(32, 0x1E), poolParams(0x95))),
            List.of()));
    s.seedUtxo(new Transaction.Input(filled(32, 0xA0), 0), baseAddress(0x11), 700L);
    s.seedSnapshots(EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, 100L);
    s.tickEpoch();
    s.tickEpoch();
    return s;
  }

  @Test
  @DisplayName("(+) W51A keeps 11.3 behaviour: the zero-delegator pool is seated at stake 0")
  void w51aSeatsTheZeroDelegatorPool() {
    LeiosPrototype.arm(LeiosPrototype.W51A);
    byte[] poolA = filled(28, 0xAA);
    byte[] poolZ = filled(28, 0x0B);
    byte[] poolE = filled(28, 0x0E);
    LedgerState s = threePools(poolA, poolZ, poolE);

    PoolDistribution candidates = s.leiosCommitteeDistributionForEpoch(102L).orElseThrow();

    assertEquals(Optional.of(0L), stakeOf(candidates, poolZ), "W51A seats Z, last, at weight 0");
    assertEquals(Optional.of(700L), stakeOf(candidates, poolA));
    assertEquals(Optional.of(0L), stakeOf(candidates, poolE));
    assertEquals(700L, candidates.totalActiveStake());
  }

  @Test
  @DisplayName("(+) V12_0 (#6381): the zero-delegator pool is excluded, the zero-stake delegator kept")
  void v12_0SelectsFromPoolDistr() {
    LeiosPrototype.arm(LeiosPrototype.V12_0);
    byte[] poolA = filled(28, 0xAA);
    byte[] poolZ = filled(28, 0x0B);
    byte[] poolE = filled(28, 0x0E);
    LedgerState s = threePools(poolA, poolZ, poolE);

    PoolDistribution candidates = s.leiosCommitteeDistributionForEpoch(102L).orElseThrow();
    PoolDistribution nesPd = s.poolDistributionForEpoch(102L).orElseThrow();

    assertEquals(
        Optional.empty(),
        stakeOf(candidates, poolZ),
        "#6381 projects leiosCandidates from calculatePoolDistr (spssNumDelegators > 0)");
    assertEquals(Optional.of(700L), stakeOf(candidates, poolA));
    assertEquals(
        Optional.of(0L),
        stakeOf(candidates, poolE),
        "a delegator at zero stake still counts: the guard counts delegators, not stake");
    assertEquals(
        nesPd.pools().size(),
        candidates.pools().size(),
        "under V12_0 the committee candidate set IS the PoolDistr");
    assertEquals(700L, candidates.totalActiveStake(), "the quorum denominator is unchanged");
  }

  @Test
  @DisplayName(
      "(-) switching the generation after a cached lookup never serves the stale candidate set")
  void prototypeSwitchAfterLookupNeverServesStaleCache() {
    byte[] poolA = filled(28, 0xAA);
    byte[] poolZ = filled(28, 0x0B);
    // Explicit per-instance switch: prime the cache under W51A, then switch to V12_0 (and back).
    LeiosPrototype.arm(LeiosPrototype.W51A);
    LedgerState s = threePools(poolA, poolZ, filled(28, 0x0E));
    assertEquals(
        Optional.of(0L),
        stakeOf(s.leiosCommitteeDistributionForEpoch(102L).orElseThrow(), poolZ),
        "W51A seats the zero-delegator pool (and caches it)");

    s.setLeiosPrototype(LeiosPrototype.V12_0);
    assertEquals(
        Optional.empty(),
        stakeOf(s.leiosCommitteeDistributionForEpoch(102L).orElseThrow(), poolZ),
        "after setLeiosPrototype(V12_0) the stale W51A cache must not be served");

    s.setLeiosPrototype(LeiosPrototype.W51A);
    assertEquals(
        Optional.of(0L),
        stakeOf(s.leiosCommitteeDistributionForEpoch(102L).orElseThrow(), poolZ),
        "switching back to W51A seats Z again");

    // Dynamic process-wide arm: a first lookup while unarmed resolves NONE (fromPoolDistr), and a
    // later LeiosPrototype.arm(W51A) must not keep serving that distribution.
    LeiosPrototype.resetForTesting();
    LedgerState dynamic = threePools(poolA, poolZ, filled(28, 0x0E));
    assertEquals(
        Optional.empty(),
        stakeOf(dynamic.leiosCommitteeDistributionForEpoch(102L).orElseThrow(), poolZ),
        "unarmed NONE follows the released 12.0.0 candidate rule");
    LeiosPrototype.arm(LeiosPrototype.W51A);
    assertEquals(
        Optional.of(0L),
        stakeOf(dynamic.leiosCommitteeDistributionForEpoch(102L).orElseThrow(), poolZ),
        "an arm landing after the first lookup re-keys the cache");
  }

  @Test
  @DisplayName("(-) the generation predicate and force rule keep W51A and V12_0 apart")
  void generationsStayApart() {
    assertFalse(LeiosPrototype.W51A.selectsLeiosCommitteeFromPoolDistr());
    assertFalse(LeiosPrototype.W51.selectsLeiosCommitteeFromPoolDistr());
    assertTrue(LeiosPrototype.V12_0.selectsLeiosCommitteeFromPoolDistr());
    assertTrue(LeiosPrototype.NONE.selectsLeiosCommitteeFromPoolDistr(), "flagless 12.0.0 follower");

    assertEquals(
        LeiosPrototype.V12_0, LeiosPrototype.reconcile(LeiosPrototype.W51A, "v12.0"));
    assertEquals(
        LeiosPrototype.V12_0, LeiosPrototype.reconcile(LeiosPrototype.W49, "12.0.0"));
    assertEquals(
        LeiosPrototype.V12_0, LeiosPrototype.resolveOverride("node-12.0.0").orElseThrow());
    // The flagless Musashi reading is untouched: live 11.3 chain still arms W51A.
    assertEquals(
        LeiosPrototype.W51A,
        LeiosPrototype.forGenesis(
            LeiosPrototype.W49,
            LeiosPrototype.MUSASHI_NETWORK_MAGIC,
            LeiosPrototype.W51_SYSTEM_START));
  }
}
