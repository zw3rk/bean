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

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Hotspot-3 regression: {@link StakeSnapshot#totalStake} must equal the sum of {@link
 * StakeSnapshot#stakeByPool}'s values — the same membership test, without the per-pool grouping —
 * so boundary read-outs can take the total without building (and discarding) the distribution.
 */
final class StakeSnapshotTotalStakeTest {

  private static byte[] pool(int b) {
    byte[] a = new byte[28];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    byte[] a = new byte[28];
    Arrays.fill(a, (byte) b);
    return Credential.keyHash(a);
  }

  private static long groupedTotal(StakeSnapshot snap) {
    long total = 0L;
    for (long stake : snap.stakeByPool().values()) {
      total = Math.addExact(total, stake);
    }
    return total;
  }

  @Test
  void totalStakeMatchesGroupedSumAndExcludesUndelegated() {
    Credential delegatedA = key(0x11);
    Credential delegatedB = key(0x22);
    Credential undelegated = key(0x33);
    Map<Credential, Long> stake = new HashMap<>();
    stake.put(delegatedA, 100L);
    stake.put(delegatedB, 200L);
    stake.put(undelegated, 1_000_000L); // registered but undelegated: no pool, must not count
    Map<Credential, byte[]> delegations = new HashMap<>();
    delegations.put(delegatedA, pool(0xAA));
    delegations.put(delegatedB, pool(0xBB));
    StakeSnapshot snap = new StakeSnapshot(stake, delegations);

    // The undelegated 1_000_000 is in the stake map but in no pool's sum, on both paths.
    assertEquals(300L, snap.totalStake());
    assertEquals(300L, groupedTotal(snap));
    assertEquals(groupedTotal(snap), snap.totalStake());
  }

  @Test
  void totalStakeIsZeroWhenNothingIsDelegated() {
    StakeSnapshot snap =
        new StakeSnapshot(Map.of(key(0x11), 500L), Map.of());
    assertEquals(0L, snap.totalStake());
    assertEquals(groupedTotal(snap), snap.totalStake());
  }

  @Test
  void totalStakeOfEmptySnapshotIsZero() {
    StakeSnapshot snap = new StakeSnapshot(Map.of(), Map.of());
    assertEquals(0L, snap.totalStake());
  }
}
