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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The {@code sample-18} hotspot: {@link StakeSnapshot#stakeByPool()} and {@link
 * StakeSnapshot#totalStake()} re-scanned ~1.3 M mainnet credentials on every call (the boundary
 * read-out calls them per block). Both are computed once and cached now; the cached values must be
 * exactly the recomputed ones.
 */
final class StakeSnapshotCacheTest {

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

  @Test
  void repeatedCallsReturnTheSameAggregates() {
    Credential delegatedA = key(0x11);
    Credential delegatedB = key(0x22);
    Credential undelegated = key(0x33);
    Map<Credential, Long> stake = new HashMap<>();
    stake.put(delegatedA, 100L);
    stake.put(delegatedB, 200L);
    stake.put(undelegated, 1_000_000L);
    Map<Credential, byte[]> delegations = new HashMap<>();
    delegations.put(delegatedA, pool(0xAA));
    delegations.put(delegatedB, pool(0xBB));
    StakeSnapshot snap = new StakeSnapshot(stake, delegations);

    // The second call must not recompute: same instances, same content.
    assertSame(snap.stakeByPool(), snap.stakeByPool());
    assertEquals(2, snap.stakeByPool().size());
    assertEquals(300L, snap.totalStake());
    assertEquals(snap.totalStake(), snap.totalStake());

    // Undelegated stake is in no pool and in no total, on the cached path too.
    long grouped = 0L;
    for (long s : snap.stakeByPool().values()) {
      grouped = Math.addExact(grouped, s);
    }
    assertEquals(300L, grouped);
    assertEquals(grouped, snap.totalStake());
  }

  @Test
  void cachedMapIsSharedAndReadOnly() {
    StakeSnapshot snap = new StakeSnapshot(Map.of(key(0x11), 500L), Map.of(key(0x11), pool(0xAA)));
    assertSame(snap.stakeByPool(), snap.stakeByPool());
    assertEquals(500L, snap.totalStake());
    assertThrows(
        UnsupportedOperationException.class, () -> snap.stakeByPool().put("00", 1L));
  }

  @Test
  void emptySnapshotCachesZero() {
    StakeSnapshot snap = new StakeSnapshot(Map.of(), Map.of());
    assertSame(snap.stakeByPool(), snap.stakeByPool());
    assertEquals(0L, snap.totalStake());
  }

  @Test
  void credentialHashCodeIsStableAndMatchesContract() {
    Credential a = key(0x11);
    Credential b = key(0x11);
    Credential script = Credential.scriptHash(key(0x11).hashReadOnly());

    assertEquals(a, b);
    assertEquals(a.hashCode(), b.hashCode());
    assertEquals(31 * Boolean.hashCode(false) + Arrays.hashCode(a.hashReadOnly()), a.hashCode());
    assertNotEquals(a, script);
    // The cached hash rejects before the array comparison: equal objects still agree.
    assertEquals(a.hashCode(), key(0x11).hashCode());
  }
}
