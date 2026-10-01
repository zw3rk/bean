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
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * L-CERT-SEATS (WS83): {@link StakeSnapshots#leiosCandidateDistributionOf} must seat EVERY
 * registered pool, zero delegators and zero stake included — cardano-ledger {@code d93c6546}'s
 * {@code leiosCandidates (ssStakePoolsSnapShot ...)}, which has no {@code spssNumDelegators} filter
 * (contrast {@code calculatePoolDistr'}'s {@code guard (spssNumDelegators spss > 0)}, the source of
 * {@link StakeSnapshots#distributionOf}/{@code nesPd}): {@code State/SnapShots.hs:506-516,600-605,
 * 619-631,654}.
 *
 * <p>bean's frozen pool set ({@link StakeSnapshot#poolVrfs()}) already carries every pool
 * registered at the freeze instant — {@link StakeSnapshots#distributionOf} just never visits one
 * absent from {@link StakeSnapshot#stakeByPool()} (no delegated credential at all). This is the
 * WP12 distinction ({@code Regression_wp12_committee_distribution_nespd_alignment}) one step
 * further: that regression pins a pool with a zero-stake delegator (kept by both methods); here the
 * pool has NO delegator at all (kept only by the Leios candidate method).
 */
final class StakeSnapshotsLeiosCandidateTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static String hex(byte[] b) {
    return HexFormat.of().formatHex(b);
  }

  private static Credential staker(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static Optional<PoolDistribution.PoolStake> entry(PoolDistribution pd, byte[] poolId) {
    return pd.pools().stream().filter(p -> Arrays.equals(p.poolId(), poolId)).findFirst();
  }

  @Test
  void seatsARegisteredPoolWithNoDelegatorAtStakeZero() {
    byte[] poolA = filled(28, 0xAA);
    byte[] poolZ = filled(28, 0x0B); // registered, nobody delegates to it
    StakeSnapshot snap = new StakeSnapshot(Map.of(staker(0x11), 60L), Map.of(staker(0x11), poolA));
    Map<String, byte[]> vrf = Map.of(hex(poolA), filled(32, 0x01), hex(poolZ), filled(32, 0x02));

    PoolDistribution pd = StakeSnapshots.leiosCandidateDistributionOf(snap, vrf);

    assertEquals(
        2, pd.pools().size(), "both the delegated and the undelegated pool are candidates");
    Optional<PoolDistribution.PoolStake> z = entry(pd, poolZ);
    assertTrue(z.isPresent(), "a registered pool with no delegator is still a Leios candidate");
    assertEquals(0L, z.get().stakeNumerator());
    assertEquals(0L, z.get().totalStake());
    assertEquals(60L, z.get().stakeDenominator(), "shares the same quorum denominator as poolA");
    assertEquals(60L, pd.totalActiveStake(), "a zero-stake candidate adds nothing to the total");
  }

  @Test
  void distributionOfOmitsWhatLeiosCandidateDistributionOfKeeps() {
    byte[] poolA = filled(28, 0xAA);
    byte[] poolZ = filled(28, 0x0B);
    StakeSnapshot snap = new StakeSnapshot(Map.of(staker(0x11), 60L), Map.of(staker(0x11), poolA));
    Map<String, byte[]> vrf = Map.of(hex(poolA), filled(32, 0x01), hex(poolZ), filled(32, 0x02));

    PoolDistribution nesPdShaped = StakeSnapshots.distributionOf(snap, vrf);
    PoolDistribution leiosCandidates = StakeSnapshots.leiosCandidateDistributionOf(snap, vrf);

    assertEquals(
        1,
        nesPdShaped.pools().size(),
        "distributionOf (nesPd's shape) never visits a pool absent from stakeByPool — correct for"
            + " VRF leader election, which is exactly what makes it wrong for the Leios committee");
    assertEquals(2, leiosCandidates.pools().size());
    assertEquals(
        nesPdShaped.totalActiveStake(),
        leiosCandidates.totalActiveStake(),
        "both share the SAME quorum/leadership denominator — only the candidate membership"
            + " differs");
  }

  @Test
  void legacySourceWithNoFrozenPoolSetFallsBackToTheSuppliedRegistrationMap() {
    byte[] poolA = filled(28, 0xAA);
    byte[] poolZ = filled(28, 0x0B);
    // 2-arg constructor: no frozen pool set (poolVrfs() == null), as a bootstrap snapshot/old
    // checkpoint carries none — the caller's live registration map is then authoritative.
    StakeSnapshot snap = new StakeSnapshot(Map.of(staker(0x11), 60L), Map.of(staker(0x11), poolA));
    Map<String, byte[]> liveRegistrations =
        Map.of(hex(poolA), filled(32, 0x01), hex(poolZ), filled(32, 0x02));

    PoolDistribution pd = StakeSnapshots.leiosCandidateDistributionOf(snap, liveRegistrations);

    assertEquals(2, pd.pools().size());
    assertTrue(entry(pd, poolZ).isPresent());
    assertEquals(0L, entry(pd, poolZ).orElseThrow().stakeNumerator());
  }

  @Test
  void aPoolDelegatedToButAbsentFromTheFrozenPoolSetIsStillDropped() {
    // Mirrors distributionOf's existing "unknown VRF" contract: a credential's delegation to a pool
    // the frozen set does not know is not a registered pool as of the freeze, so it is not a Leios
    // candidate either — only the pool SET decides candidacy, never stakeByPool.
    byte[] poolA = filled(28, 0xAA);
    byte[] poolUnknown = filled(28, 0xCC);
    StakeSnapshot snap =
        new StakeSnapshot(
            Map.of(staker(0x11), 60L, staker(0x22), 40L),
            Map.of(staker(0x11), poolA, staker(0x22), poolUnknown));
    Map<String, byte[]> vrf = Map.of(hex(poolA), filled(32, 0x01));

    PoolDistribution pd = StakeSnapshots.leiosCandidateDistributionOf(snap, vrf);

    assertEquals(1, pd.pools().size());
    assertEquals(hex(poolA), hex(pd.pools().get(0).poolId()));
    assertEquals(100L, pd.totalActiveStake(), "the unknown pool's stake still counts toward it");
  }
}
