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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ConcurrentModificationException;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** The primitive-array credential map, its {@code Map} view, and canonical key sharing. */
final class CredentialLongMapTest {

  private static Credential cred(int i) {
    byte[] h = new byte[28];
    h[0] = (byte) i;
    h[1] = (byte) (i >>> 8);
    h[2] = (byte) (i >>> 16);
    return new Credential((i & 1) == 1, h);
  }

  @Test
  void emptyMapHasNothing() {
    CredentialLongMap m = new CredentialLongMap();
    assertEquals(0, m.size());
    assertTrue(m.isEmpty());
    assertEquals(-1L, m.getOrDefault(cred(1), -1L));
    assertFalse(m.containsKey(cred(1)));
    assertFalse(m.remove(cred(1)));
    assertTrue(m.asMapView().isEmpty());
    assertFalse(m.asMapView().entrySet().iterator().hasNext());
  }

  @Test
  void putGetAddRemove() {
    CredentialLongMap m = new CredentialLongMap();
    assertTrue(m.put(cred(1), 5));
    assertFalse(m.put(cred(1), 7), "overwrite is not a new key");
    assertEquals(7L, m.getOrDefault(cred(1), 0));
    assertEquals(10L, m.add(cred(1), 3));
    assertEquals(4L, m.add(cred(2), 4), "absent counts as 0");
    assertEquals(2, m.size());
    assertTrue(m.remove(cred(1)));
    assertFalse(m.containsKey(cred(1)));
    assertEquals(1, m.size());
    assertEquals(0L, m.add(cred(2), -4), "a zero total is still present");
    assertTrue(m.containsKey(cred(2)));
  }

  @Test
  void boundaryLongsSurvive() {
    CredentialLongMap m = new CredentialLongMap();
    m.put(cred(1), Long.MAX_VALUE);
    m.put(cred(2), Long.MIN_VALUE);
    m.put(cred(3), 0L);
    assertEquals(Long.MAX_VALUE, m.getOrDefault(cred(1), -1));
    assertEquals(Long.MIN_VALUE, m.getOrDefault(cred(2), -1));
    assertEquals(0L, m.getOrDefault(cred(3), -1), "zero is present, not absent");
    assertEquals(Long.MIN_VALUE, m.add(cred(1), 1), "add wraps like Long::sum");
  }

  @Test
  void equalButDistinctKeyInstancesAreTheSameKey() {
    CredentialLongMap m = new CredentialLongMap();
    m.put(cred(9), 1);
    assertEquals(1L, m.getOrDefault(cred(9), 0));
    assertFalse(m.put(cred(9), 2));
    assertEquals(1, m.size());
  }

  /** (regression) growth rehashes every entry, including past several doublings. */
  @Test
  void rehashKeepsEveryEntry() {
    CredentialLongMap m = new CredentialLongMap();
    int n = 10_000;
    for (int i = 0; i < n; i++) {
      m.put(cred(i), i * 3L);
    }
    assertEquals(n, m.size());
    for (int i = 0; i < n; i++) {
      assertEquals(i * 3L, m.getOrDefault(cred(i), -1), "entry " + i);
    }
  }

  /** (regression) heavy remove/insert churn at a fixed population must not grow without bound. */
  @Test
  void tombstoneChurnCompactsInsteadOfGrowing() {
    CredentialLongMap m = new CredentialLongMap();
    for (int i = 0; i < 100; i++) {
      m.put(cred(i), i);
    }
    int cap = m.capacity();
    for (int round = 0; round < 50_000; round++) {
      m.put(cred(100 + round), round); // a fresh key in, then straight out: one tombstone a round
      m.remove(cred(100 + round));
    }
    assertEquals(100, m.size());
    assertTrue(m.capacity() <= cap * 4, "capacity " + m.capacity() + " vs " + cap);
    for (int i = 0; i < 100; i++) {
      assertTrue(m.containsKey(cred(i)));
    }
  }

  @Test
  void removedKeyCanBeReinsertedAndOthersStillFound() {
    CredentialLongMap m = new CredentialLongMap();
    for (int i = 0; i < 200; i++) {
      m.put(cred(i), i);
    }
    for (int i = 0; i < 200; i += 2) {
      assertTrue(m.remove(cred(i)));
    }
    for (int i = 1; i < 200; i += 2) {
      assertEquals(i, m.getOrDefault(cred(i), -1), "probe chain across tombstones");
    }
    m.put(cred(0), 42);
    assertEquals(42L, m.getOrDefault(cred(0), -1));
    assertEquals(101, m.size());
  }

  @Test
  void randomOpsAgreeWithHashMap() {
    Random rnd = new Random(7);
    CredentialLongMap m = new CredentialLongMap();
    Map<Credential, Long> ref = new HashMap<>();
    for (int i = 0; i < 40_000; i++) {
      Credential c = cred(rnd.nextInt(500));
      switch (rnd.nextInt(3)) {
        case 0 -> {
          long v = rnd.nextLong();
          m.put(c, v);
          ref.put(c, v);
        }
        case 1 -> {
          long d = rnd.nextInt(1000) - 500;
          m.add(c, d);
          ref.merge(c, d, Long::sum);
        }
        default -> assertEquals(ref.remove(c) != null, m.remove(c));
      }
    }
    assertEquals(ref, m.asMapView());
    assertEquals(ref.size(), m.size());
  }

  @Test
  void mapViewReadsIterationAndEquality() {
    CredentialLongMap m = new CredentialLongMap();
    Map<Credential, Long> ref = new HashMap<>();
    for (int i = 0; i < 3_000; i++) { // more than one iteration chunk
      m.put(cred(i), i);
      ref.put(cred(i), (long) i);
    }
    Map<Credential, Long> view = m.asMapView();
    assertEquals(ref, view);
    assertEquals(ref.hashCode(), view.hashCode());
    assertEquals(3_000, view.size());
    assertEquals(5L, view.get(cred(5)));
    assertNull(view.get(cred(99_999)));
    assertNull(view.get("not a credential"));
    assertEquals(-1L, view.getOrDefault(cred(99_999), -1L));
    long[] sum = {0};
    view.forEach((k, v) -> sum[0] += v);
    assertEquals(3_000L * 2_999 / 2, sum[0]);
    assertThrows(UnsupportedOperationException.class, () -> view.put(cred(1), 1L));
    assertSame(m, CredentialLongMap.ownerOf(view));
    assertNull(CredentialLongMap.ownerOf(ref));
  }

  @Test
  void iteratorFailsFastWhenRebuiltBetweenChunks() {
    CredentialLongMap m = new CredentialLongMap();
    for (int i = 0; i < 2_000; i++) {
      m.put(cred(i), i);
    }
    Iterator<Map.Entry<Credential, Long>> it = m.asMapView().entrySet().iterator();
    it.next();
    m.clear();
    assertThrows(
        ConcurrentModificationException.class,
        () -> {
          while (it.hasNext()) {
            it.next();
          }
        });
  }

  @Test
  void copyIsIndependentAndCopyOfAcceptsAnyMap() {
    CredentialLongMap m = new CredentialLongMap();
    m.put(cred(1), 1);
    CredentialLongMap c = m.copy();
    c.put(cred(2), 2);
    m.remove(cred(1));
    assertEquals(2, c.size());
    assertEquals(0, m.size());
    assertEquals(1L, c.getOrDefault(cred(1), 0));
    assertFalse(m.containsKey(cred(2)));
    CredentialLongMap fromView = CredentialLongMap.copyOf(c.asMapView());
    fromView.put(cred(3), 3);
    assertFalse(c.containsKey(cred(3)));
    assertEquals(Map.of(cred(5), 9L), CredentialLongMap.copyOf(Map.of(cred(5), 9L)).asMapView());
  }

  @Test
  void concurrentModeKeepsBehaviour() {
    CredentialLongMap m = new CredentialLongMap();
    m.put(cred(1), 1);
    m.makeConcurrent();
    m.makeConcurrent();
    m.add(cred(1), 1);
    m.put(cred(2), 2);
    assertEquals(Map.of(cred(1), 2L, cred(2), 2L), m.asMapView());
    assertTrue(m.remove(cred(2)));
  }

  @Test
  void stakeSnapshotKeepsTheStakeInACredentialLongMap() {
    Map<Credential, Long> src = new HashMap<>(Map.of(cred(1), 10L, cred(2), 20L));
    StakeSnapshot s = new StakeSnapshot(src, Map.of());
    assertTrue(CredentialLongMap.ownerOf(s.stake()) != null, "copied into primitive arrays");
    assertEquals(src, s.stake());
    src.put(cred(3), 30L);
    assertEquals(2, s.stake().size(), "the snapshot does not alias the caller's map");
    StakeSnapshot again = new StakeSnapshot(s.stake(), Map.of());
    assertSame(s.stake(), again.stake(), "an existing view is kept as is");
  }

  /** (regression) restore leaves one Credential instance per distinct credential across maps. */
  @Test
  void checkpointRestoreSharesOneCredentialInstance() {
    Credential c = cred(77);
    byte[] pool = new byte[28];
    pool[0] = 1;
    StakeSnapshot snap = new StakeSnapshot(Map.of(c, 5L), Map.of(c, pool));
    LedgerState s = new LedgerState();
    s.seedSnapshots(snap, snap, snap, 100L);
    s.seedDelegations(Map.of(c, pool));
    s.seedRegisteredStake(List.of(c));

    LedgerState.Snapshot decoded =
        LedgerStateCheckpointCodec.decode(LedgerStateCheckpointCodec.encode(s.snapshot()));
    var snaps = decoded.snapshots().orElseThrow();
    Credential inMark = snaps.mark().stake().keySet().iterator().next();
    Credential inSet = snaps.set().stake().keySet().iterator().next();
    Credential inDeleg = decoded.delegations().keySet().iterator().next();
    Credential inReg = decoded.registeredStake().iterator().next();
    assertEquals(c, inMark);
    assertSame(inMark, inSet);
    assertSame(inMark, inDeleg);
    assertSame(inMark, inReg);
    assertEquals(5L, snaps.mark().stake().get(c));

    LedgerState restored = new LedgerState();
    restored.restore(decoded);
    assertEquals(5L, restored.snapshot().snapshots().orElseThrow().go().stake().get(c));
  }
}
