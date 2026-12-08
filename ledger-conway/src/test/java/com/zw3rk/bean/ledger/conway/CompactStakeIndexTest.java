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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.IncrementalStake.StakeRef;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** {@link CompactStakeIndex}: a primitive open-addressed table that must behave like a HashMap. */
final class CompactStakeIndexTest {

  private static Transaction.Input in(long seed, long ix) {
    byte[] id = new byte[32];
    new Random(seed).nextBytes(id);
    return new Transaction.Input(id, ix);
  }

  private static Credential cred(int b) {
    byte[] h = new byte[28];
    h[0] = (byte) b;
    h[27] = (byte) (b >>> 8);
    return Credential.keyHash(h);
  }

  // ---- basic map semantics ---------------------------------------------------------------------

  @Test
  void putGetOverwriteRemove() {
    CompactStakeIndex t = new CompactStakeIndex();
    Transaction.Input k = in(1, 0);
    assertNull(t.get(k));
    assertNull(t.put(k, cred(1), 5));
    assertEquals(new StakeRef(cred(1), 5), t.get(k));
    assertEquals(new StakeRef(cred(1), 5), t.put(k, cred(2), 9));
    assertEquals(new StakeRef(cred(2), 9), t.get(k));
    assertEquals(1, t.size());
    assertEquals(new StakeRef(cred(2), 9), t.remove(k));
    assertNull(t.remove(k));
    assertNull(t.get(k));
    assertEquals(0, t.size());
    assertTrue(t.isEmpty());
  }

  @Test
  void keysDifferingInOneComponentAreDistinct() {
    CompactStakeIndex t = new CompactStakeIndex();
    byte[] id = new byte[32];
    for (int pos : new int[] {0, 7, 8, 15, 16, 23, 24, 31}) {
      byte[] other = id.clone();
      other[pos] = 1;
      t.put(new Transaction.Input(other, 0), cred(pos), pos);
    }
    t.put(new Transaction.Input(id, 0), cred(100), 100);
    t.put(new Transaction.Input(id, 1), cred(101), 101);
    assertEquals(10, t.size());
    assertEquals(100, t.get(new Transaction.Input(id, 0)).coin());
    assertEquals(101, t.get(new Transaction.Input(id, 1)).coin());
  }

  @Test
  void boundaryOutputIndicesAndCoins() {
    CompactStakeIndex t = new CompactStakeIndex();
    byte[] id = new byte[32];
    long[] ixs = {
      0, 1, 65535, Integer.MAX_VALUE, Integer.MIN_VALUE, -1, 4294967295L, Long.MAX_VALUE, Long.MIN_VALUE
    };
    long[] coins = {0, 1, Long.MAX_VALUE, Long.MAX_VALUE - 1, 0, 7, 8, 9, 10};
    for (int i = 0; i < ixs.length; i++) {
      t.put(new Transaction.Input(id, ixs[i]), cred(i), coins[i]);
    }
    assertEquals(ixs.length, t.size());
    for (int i = 0; i < ixs.length; i++) {
      StakeRef r = t.get(new Transaction.Input(id, ixs[i]));
      assertEquals(new StakeRef(cred(i), coins[i]), r, "ix " + ixs[i]);
    }
    // a "negative" int and its uint32 twin must stay distinct keys
    assertNotNull(t.get(new Transaction.Input(id, -1)));
    assertNotNull(t.get(new Transaction.Input(id, 4294967295L)));
    for (long ix : ixs) {
      assertNotNull(t.remove(new Transaction.Input(id, ix)));
    }
    assertEquals(0, t.size());
  }

  @Test
  void unusualTxIdLengthsUseTheOverflowPath() {
    CompactStakeIndex t = new CompactStakeIndex();
    Transaction.Input shortId = new Transaction.Input(new byte[] {1, 2, 3}, 0);
    Transaction.Input empty = new Transaction.Input(new byte[0], 0);
    t.put(shortId, cred(1), 11);
    t.put(empty, cred(2), 22);
    t.put(in(1, 0), cred(3), 33);
    assertEquals(3, t.size());
    assertEquals(11, t.get(shortId).coin());
    assertEquals(22, t.get(empty).coin());
    assertEquals(3, t.view().size());
    Map<Transaction.Input, StakeRef> copy = new HashMap<>(t.view());
    assertEquals(3, copy.size());
    assertEquals(new StakeRef(cred(1), 11), t.remove(shortId));
    assertNull(t.get(shortId));
    assertEquals(2, t.size());
  }

  // ---- growth, tombstones, collisions ----------------------------------------------------------

  @Test
  void rehashKeepsEveryEntryAndMatchesAHashMapModel() {
    CompactStakeIndex t = new CompactStakeIndex();
    Map<Transaction.Input, StakeRef> model = new HashMap<>();
    int n = 20_000;
    for (int i = 0; i < n; i++) {
      Transaction.Input k = in(i, i % 3);
      StakeRef v = new StakeRef(cred(i % 50), i);
      t.put(k, v);
      model.put(k, v);
    }
    assertEquals(model.size(), t.size());
    assertEquals(model, t.view());
    assertTrue(t.capacity() >= n / 0.80, "grew beyond the load factor: " + t.capacity());
    for (int i = 0; i < n; i += 2) {
      Transaction.Input k = in(i, i % 3);
      assertEquals(model.remove(k), t.remove(k));
    }
    assertEquals(model, t.view());
  }

  @Test
  void churnCompactsTombstonesWithoutGrowing() {
    CompactStakeIndex t = new CompactStakeIndex();
    // hold ~100 live entries while churning 50_000 distinct keys through the table
    for (int i = 0; i < 50_000; i++) {
      t.put(in(i, 0), cred(1), i);
      if (i >= 100) {
        assertNotNull(t.remove(in(i - 100, 0)));
      }
    }
    assertEquals(100, t.size());
    assertTrue(t.capacity() <= 512, "tombstones must be compacted, capacity=" + t.capacity());
    for (int i = 49_900; i < 50_000; i++) {
      assertEquals(i, t.get(in(i, 0)).coin());
    }
  }

  @Test
  void removedSlotsAreReusedAndProbeChainsStayIntact() {
    CompactStakeIndex t = new CompactStakeIndex();
    Map<Transaction.Input, StakeRef> model = new HashMap<>();
    Random rnd = new Random(7);
    for (int step = 0; step < 100_000; step++) {
      Transaction.Input k = in(rnd.nextInt(600), rnd.nextInt(2));
      if (rnd.nextInt(3) == 0) {
        assertEquals(model.remove(k), t.remove(k));
      } else {
        StakeRef v = new StakeRef(cred(rnd.nextInt(40)), rnd.nextInt(1000));
        assertEquals(model.put(k, v), t.put(k, v));
      }
      if (step % 5000 == 0) {
        assertEquals(model, t.view());
      }
    }
    assertEquals(model, t.view());
    assertEquals(model.size(), t.size());
  }

  @Test
  void clusteredKeysThatShareHighBytesStillResolve() {
    // 5_000 txIds that differ only in the last 2 bytes: a weak hash would chain them all
    CompactStakeIndex t = new CompactStakeIndex();
    for (int i = 0; i < 5_000; i++) {
      byte[] id = new byte[32];
      id[30] = (byte) (i >>> 8);
      id[31] = (byte) i;
      t.put(new Transaction.Input(id, 0), cred(i % 7), i);
    }
    for (int i = 0; i < 5_000; i++) {
      byte[] id = new byte[32];
      id[30] = (byte) (i >>> 8);
      id[31] = (byte) i;
      assertEquals(i, t.get(new Transaction.Input(id, 0)).coin());
    }
  }

  // ---- dictionary, footprint -------------------------------------------------------------------

  @Test
  void eachDistinctCredentialIsStoredOnce() {
    CompactStakeIndex t = new CompactStakeIndex();
    for (int i = 0; i < 1000; i++) {
      t.put(in(i, 0), cred(i % 3), 1); // a fresh, equal-but-distinct instance every time
    }
    assertEquals(3, t.distinctCredentials());
    StakeRef a = t.get(in(0, 0));
    StakeRef b = t.get(in(3, 0));
    assertSame(a.credential(), b.credential(), "equal credentials share one instance");
  }

  @Test
  void slotsCostFortyEightBytesInPrimitiveArrays() {
    CompactStakeIndex t = new CompactStakeIndex();
    for (int i = 0; i < 10_000; i++) {
      t.put(in(i, 0), cred(i % 10), i);
    }
    assertEquals(48L * t.capacity(), t.arrayBytes());
    double perEntry = (double) t.arrayBytes() / t.size();
    // load is between 0.36 and 0.72, so between 66 and 134 B/entry before the HashMap's ~130 B +
    // 5 objects; the point is zero per-entry objects, asserted through the dictionary size above
    assertTrue(perEntry <= 48 / 0.35, "bytes per entry " + perEntry);
  }

  // ---- bulk operations -------------------------------------------------------------------------

  @Test
  void shareFromCopiesEntriesAndSharesCredentialInstances() {
    CompactStakeIndex a = new CompactStakeIndex();
    for (int i = 0; i < 500; i++) {
      a.put(in(i, 0), cred(i % 9), i);
    }
    CompactStakeIndex b = new CompactStakeIndex();
    b.put(in(9999, 0), cred(77), 1); // replaced by the share
    b.shareFrom(a);
    assertEquals(a.view(), b.view());
    assertTrue(a.contentEquals(b));
    assertEquals(500, b.sharedEntriesWith(a));
    // independent after the share
    b.remove(in(0, 0));
    a.put(in(10_000, 0), cred(1), 1);
    assertFalse(a.contentEquals(b));
    assertEquals(499, b.sharedEntriesWith(a));
    assertNull(b.get(in(10_000, 0)));
    assertNotNull(a.get(in(0, 0)));
  }

  @Test
  void contentEqualsDetectsEveryKindOfDifference() {
    CompactStakeIndex a = new CompactStakeIndex();
    CompactStakeIndex b = new CompactStakeIndex();
    assertTrue(a.contentEquals(b));
    a.put(in(1, 0), cred(1), 5);
    assertFalse(a.contentEquals(b)); // size
    b.put(in(1, 0), cred(1), 6);
    assertFalse(a.contentEquals(b)); // coin
    b.put(in(1, 0), cred(2), 5);
    assertFalse(a.contentEquals(b)); // credential
    b.put(in(1, 0), cred(1), 5);
    assertTrue(a.contentEquals(b));
    b.remove(in(1, 0));
    b.put(in(2, 0), cred(1), 5);
    assertFalse(a.contentEquals(b)); // key
  }

  @Test
  void clearEmptiesTheTable() {
    CompactStakeIndex t = new CompactStakeIndex();
    t.put(in(1, 0), cred(1), 1);
    t.put(new Transaction.Input(new byte[2], 0), cred(1), 1);
    t.clear();
    assertEquals(0, t.size());
    assertNull(t.get(in(1, 0)));
    assertTrue(t.view().isEmpty());
  }

  // ---- map view --------------------------------------------------------------------------------

  @Test
  void viewIsAFullMapEqualToAHashMap() {
    CompactStakeIndex t = new CompactStakeIndex();
    Map<Transaction.Input, StakeRef> model = new HashMap<>();
    for (int i = 0; i < 3000; i++) { // > one iterator chunk
      Transaction.Input k = in(i, 0);
      t.put(k, cred(i % 5), i);
      model.put(k, new StakeRef(cred(i % 5), i));
    }
    Map<Transaction.Input, StakeRef> v = t.view();
    assertEquals(model, v);
    assertEquals(v, model);
    assertEquals(model.hashCode(), v.hashCode());
    assertEquals(model, new HashMap<>(v));
    assertTrue(v.containsKey(in(5, 0)));
    assertFalse(v.containsKey(in(5, 1)));
    assertNull(v.get("not an input"));
  }

  @Test
  void iteratingWhileTheTableIsRebuiltFailsFast() {
    CompactStakeIndex t = new CompactStakeIndex();
    for (int i = 0; i < 4000; i++) {
      t.put(in(i, 0), cred(1), i);
    }
    var it = t.view().entrySet().iterator();
    it.next();
    for (int i = 4000; i < 20_000; i++) {
      t.put(in(i, 0), cred(1), i);
    }
    assertThrows(
        java.util.ConcurrentModificationException.class,
        () -> {
          while (it.hasNext()) {
            it.next();
          }
        });
  }

  // ---- concurrency -----------------------------------------------------------------------------

  @Test
  void concurrentReadersSeeConsistentEntriesWhileOneWriterFolds() throws Exception {
    CompactStakeIndex t = new CompactStakeIndex();
    t.makeConcurrent();
    int n = 30_000;
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread writer =
        new Thread(
            () -> {
              try {
                for (int i = 0; i < n; i++) {
                  t.put(in(i, 0), cred(i % 11), i);
                  if (i % 3 == 0 && i > 0) {
                    t.remove(in(i - 1, 0));
                  }
                }
              } catch (Throwable e) {
                failure.compareAndSet(null, e);
              }
            });
    Thread[] readers = new Thread[3];
    for (int r = 0; r < readers.length; r++) {
      int rr = r;
      readers[r] =
          new Thread(
              () -> {
                try {
                  Random rnd = new Random(rr);
                  while (writer.isAlive()) {
                    int i = rnd.nextInt(n);
                    StakeRef got = t.get(in(i, 0));
                    // an entry is either absent or exactly what the writer stored for that key
                    if (got != null
                        && (got.coin() != i || !got.credential().equals(cred(i % 11)))) {
                      throw new AssertionError("torn read for " + i + ": " + got);
                    }
                    t.size();
                  }
                } catch (Throwable e) {
                  failure.compareAndSet(null, e);
                }
              });
    }
    for (Thread r : readers) {
      r.start();
    }
    writer.start();
    writer.join(60_000);
    for (Thread r : readers) {
      r.join(10_000);
    }
    if (failure.get() != null) {
      throw new AssertionError(failure.get());
    }
    Map<Transaction.Input, StakeRef> model = new HashMap<>();
    for (int i = 0; i < n; i++) {
      model.put(in(i, 0), new StakeRef(cred(i % 11), i));
      if (i % 3 == 0 && i > 0) {
        model.remove(in(i - 1, 0));
      }
    }
    assertEquals(model, t.view());
  }

  // ---- capacity steps --------------------------------------------------------------------------

  @Test
  void capacitiesStepThroughPowersOfTwoAndThreeTimesPowersOfTwo() {
    int cap = 16;
    int[] expected = {24, 32, 48, 64, 96, 128};
    for (int e : expected) {
      cap = CompactStakeIndex.nextCapacity(cap);
      assertEquals(e, cap);
    }
  }

  @Test
  void aMainnetSizedTableTakesTwelveMillionSlotsNotSixteenMillion() {
    // 9.5 M outputs: doubling would land on 2^24 = 16,777,216 slots (805 MB); the 3*2^22 step
    // holds them at 75.5 % load in 604 MB.
    int cap = CompactStakeIndex.capacityFor(9_500_000);
    assertEquals(3 << 22, cap);
    assertEquals(604_000_000L, 48L * cap, 1_000_000L);
  }

  // ---- copy-on-write sharing -------------------------------------------------------------------

  @Test
  void shareFromClonesNoArraysAndKeepsDeltasSmall() {
    CompactStakeIndex live = new CompactStakeIndex();
    for (int i = 0; i < 20_000; i++) {
      live.put(in(i, 0), cred(i % 7), i);
    }
    int tableSlots = live.capacity();
    CompactStakeIndex settled = new CompactStakeIndex();
    settled.shareFrom(live);
    // one shared table plus two 16-slot deltas, not two tables
    assertEquals(tableSlots + 2 * 16, live.capacity() + settled.capacity() - tableSlots);
    for (int i = 0; i < 100; i++) {
      live.put(in(100_000 + i, 0), cred(1), i);
      live.remove(in(i, 0));
    }
    // each capacity() counts the shared base, so subtract it once: one table plus two small deltas
    assertTrue(live.capacity() + settled.capacity() - tableSlots < tableSlots + 2 * 1024);
    assertEquals(20_000, settled.size());
    assertEquals(20_000, live.size());
    assertNotNull(settled.get(in(0, 0)));
    assertNull(live.get(in(0, 0)));
    assertNull(settled.get(in(100_000, 0)));
    assertEquals(new StakeRef(cred(1), 0), live.get(in(100_000, 0)));
  }

  @Test
  void sharedPairTracksTwoHashMapsThroughRandomChurnAndFolds() {
    for (boolean concurrent : new boolean[] {false, true}) {
      Random rnd = new Random(42);
      CompactStakeIndex live = new CompactStakeIndex();
      Map<Transaction.Input, StakeRef> liveModel = new HashMap<>();
      for (int i = 0; i < 3_000; i++) {
        Transaction.Input k = in(i, i % 3);
        live.put(k, cred(i % 11), i);
        liveModel.put(k, new StakeRef(cred(i % 11), i));
      }
      live.put(new Transaction.Input(new byte[5], 1), cred(3), 8); // overflow entry
      liveModel.put(new Transaction.Input(new byte[5], 1), new StakeRef(cred(3), 8));
      CompactStakeIndex settled = new CompactStakeIndex();
      if (concurrent) {
        live.makeConcurrent();
        settled.makeConcurrent();
      }
      settled.shareFrom(live);
      Map<Transaction.Input, StakeRef> settledModel = new HashMap<>(liveModel);
      for (int step = 0; step < 40_000; step++) {
        boolean onLive = rnd.nextBoolean();
        CompactStakeIndex t = onLive ? live : settled;
        Map<Transaction.Input, StakeRef> m = onLive ? liveModel : settledModel;
        Transaction.Input k = in(rnd.nextInt(6_000), rnd.nextInt(3));
        switch (rnd.nextInt(3)) {
          case 0 -> {
            StakeRef v = new StakeRef(cred(rnd.nextInt(20)), rnd.nextInt(1000));
            assertEquals(m.put(k, v), t.put(k, v));
          }
          case 1 -> assertEquals(m.remove(k), t.remove(k));
          default -> assertEquals(m.get(k), t.get(k));
        }
        if (step % 10_000 == 9_999) {
          assertEquals(liveModel, live.view());
          assertEquals(settledModel, settled.view());
          assertEquals(liveModel.size(), live.size());
          assertEquals(settledModel.size(), settled.size());
        }
      }
      assertEquals(liveModel, live.view());
      assertEquals(settledModel, settled.view());
    }
  }

  @Test
  void aLargeDeltaFoldsIntoAStandaloneTableAndTheOtherSideKeepsTheBase() {
    CompactStakeIndex live = new CompactStakeIndex();
    for (int i = 0; i < 2_000; i++) {
      live.put(in(i, 0), cred(1), i);
    }
    CompactStakeIndex settled = new CompactStakeIndex();
    settled.shareFrom(live);
    for (int i = 0; i < 2_000; i += 2) {
      live.remove(in(i, 0)); // 1000 deletions: beyond a quarter of the base
    }
    for (int i = 0; i < 2_000; i++) {
      assertEquals(i % 2 == 1, live.get(in(i, 0)) != null);
      assertEquals(new StakeRef(cred(1), i), settled.get(in(i, 0)));
    }
    assertEquals(1_000, live.size());
    assertEquals(2_000, settled.size());
    // a fresh share re-converges the pair on one table
    settled.shareFrom(live);
    assertTrue(live.contentEquals(settled));
    assertEquals(1_000, settled.sharedEntriesWith(live));
  }

  @Test
  void canonicalReturnsTheSameInstanceForEqualCredentials() {
    CompactStakeIndex index = new CompactStakeIndex();
    Credential first = cred(7);
    index.put(in(1, 0), first, 5);
    // An equal-but-distinct instance resolves to the registered canonical one.
    Credential probe = cred(7);
    assertFalse(probe == first);
    CompactStakeIndex.CredentialDict dict = index.dict();
    assertSame(first, dict.canonical(first));
    assertSame(first, dict.canonical(probe));
    // Registering through canonical itself interns the instance it is given.
    Credential fresh = cred(9);
    assertSame(fresh, dict.canonical(fresh));
    assertSame(fresh, dict.canonical(cred(9)));
  }

  @Test
  void canonicalHitThroughputSanity() {
    CompactStakeIndex index = new CompactStakeIndex();
    for (int i = 0; i < 20_000; i++) {
      index.put(in(i, 0), cred(i % 251), i);
    }
    CompactStakeIndex.CredentialDict dict = index.dict();
    Credential[] probes = new Credential[20_000];
    Random rnd = new Random(0xCA90);
    for (int i = 0; i < probes.length; i++) {
      probes[i] = cred(rnd.nextInt(251));
    }
    long start = System.nanoTime();
    for (int round = 0; round < 10; round++) {
      for (Credential probe : probes) {
        dict.canonical(probe);
      }
    }
    long millis = (System.nanoTime() - start) / 1_000_000;
    System.out.println("canonical: 200,000 interned hits took " + millis + "ms");
    assertTrue(millis < 30_000, "200,000 canonical hits must take well under 30s");
  }

  @Test
  void viewOfASharedIndexListsEachEntryOnceWithTheDeltaWinning() {
    CompactStakeIndex live = new CompactStakeIndex();
    for (int i = 0; i < 100; i++) {
      live.put(in(i, 0), cred(1), i);
    }
    CompactStakeIndex settled = new CompactStakeIndex();
    settled.shareFrom(live);
    settled.put(in(5, 0), cred(2), 500); // overrides a base entry
    settled.remove(in(6, 0)); // hides a base entry
    settled.put(in(1_000, 0), cred(2), 7); // new
    Map<Transaction.Input, StakeRef> seen = new HashMap<>();
    settled.forEach((k, v) -> assertNull(seen.put(k, v)));
    assertEquals(100, seen.size());
    assertEquals(new StakeRef(cred(2), 500), seen.get(in(5, 0)));
    assertFalse(seen.containsKey(in(6, 0)));
    assertEquals(new StakeRef(cred(2), 7), seen.get(in(1_000, 0)));
  }
}
