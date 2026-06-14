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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Plan 1b step 3 ({@code lode/plan/block-producer-readiness.md}): the mark/set/go rotation and the
 * aggregation of the {@code set} snapshot into the per-pool {@link PoolDistribution} the VRF leader
 * check uses. The {@code set} snapshot is the one that governs leader election in the current epoch
 * (verified vs the Preview snapshot, snapshot-format.md line 183).
 */
final class StakeSnapshotsTest {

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

  /** A snapshot where each given credential stakes the given coin to the given pool. */
  private static StakeSnapshot snapshot(
      Map<Credential, Long> stake, Map<Credential, byte[]> delegations) {
    return new StakeSnapshot(stake, delegations);
  }

  @Test
  void distributionOfAggregatesStakeByPool() {
    byte[] poolA = filled(28, 0xAA);
    byte[] poolB = filled(28, 0xBB);
    StakeSnapshot snap =
        snapshot(
            Map.of(staker(0x11), 60L, staker(0x22), 40L),
            Map.of(staker(0x11), poolA, staker(0x22), poolB));
    Map<String, byte[]> vrf = Map.of(hex(poolA), filled(32, 0x01), hex(poolB), filled(32, 0x02));

    PoolDistribution pd = StakeSnapshots.distributionOf(snap, vrf);

    assertEquals(100L, pd.totalActiveStake());
    assertEquals(2, pd.pools().size());
    for (PoolDistribution.PoolStake p : pd.pools()) {
      if (hex(p.poolId()).equals(hex(poolA))) {
        assertEquals(60L, p.stakeNumerator());
        assertEquals(100L, p.stakeDenominator());
        assertArrayEquals(filled(32, 0x01), p.vrfKeyHash());
      } else {
        assertEquals(40L, p.stakeNumerator());
        assertEquals(100L, p.stakeDenominator());
      }
    }
  }

  @Test
  void distributionDropsUnknownVrfPoolButKeepsItInTheDenominator() {
    byte[] poolA = filled(28, 0xAA);
    byte[] poolB = filled(28, 0xBB);
    StakeSnapshot snap =
        snapshot(
            Map.of(staker(0x11), 60L, staker(0x22), 40L),
            Map.of(staker(0x11), poolA, staker(0x22), poolB));
    // VRF key known only for poolA: poolB is dropped (cannot be leader-validated) but its 40 still
    // counts toward the denominator, so poolA's σ is the true 60/100.
    Map<String, byte[]> vrf = Map.of(hex(poolA), filled(32, 0x01));

    PoolDistribution pd = StakeSnapshots.distributionOf(snap, vrf);

    assertEquals(1, pd.pools().size());
    assertEquals(hex(poolA), hex(pd.pools().get(0).poolId()));
    assertEquals(60L, pd.pools().get(0).stakeNumerator());
    assertEquals(100L, pd.pools().get(0).stakeDenominator());
    assertEquals(100L, pd.totalActiveStake());
  }

  @Test
  void rotateShiftsMarkSetGoAndAdvancesEpoch() {
    StakeSnapshot m = snapshot(Map.of(), Map.of());
    StakeSnapshot s = snapshot(Map.of(), Map.of());
    StakeSnapshot g = snapshot(Map.of(), Map.of());
    StakeSnapshots snaps = new StakeSnapshots(m, s, g, 5L);

    StakeSnapshot fresh = snapshot(Map.of(), Map.of());
    snaps.rotate(fresh);

    assertSame(fresh, snaps.mark()); // freshly frozen
    assertSame(m, snaps.set()); // old mark now governs leader election
    assertSame(s, snaps.go()); // old set rolled to go
    assertEquals(6L, snaps.currentEpoch());
  }
}
