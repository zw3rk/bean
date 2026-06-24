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
package com.zw3rk.bean.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The L2 {@link LedgerHandle} (ADR-0023): an immutable diff-layer chain over a settled {@link
 * LsmUtxoStore}. Positive (created/updated shadow the settled runs), negative (tombstones hide
 * settled values; newest layer wins), fork independence (apply yields independent successors that
 * leave the parent untouched), and a randomized differential against a reference live-view map.
 */
final class LedgerHandleTest {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  private static byte[] txId(int n) {
    byte[] t = new byte[32];
    t[0] = (byte) n;
    t[1] = (byte) (n >>> 8);
    return t;
  }

  private static byte[] val(int n) {
    return new byte[] {(byte) n, (byte) (n >>> 8), (byte) (n >>> 16), (byte) (n >>> 24)};
  }

  private static UtxoKey key(int id, int ix) {
    return new UtxoKey(txId(id), ix);
  }

  /** A settled store holding {@code (1,0)->100} and {@code (2,0)->200}, flushed into a run. */
  private static LsmUtxoStore settledWith12(Path dir) throws IOException {
    LsmUtxoStore s = LsmUtxoStore.create(dir, BPK);
    s.put(txId(1), 0, val(100), 5);
    s.put(txId(2), 0, val(200), 5);
    s.flush(5); // settle into a run; the memtable is now empty (L2 holds volatile state in layers)
    return s;
  }

  @Test
  void baseReadsThroughToSettled(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore s = settledWith12(dir)) {
      LedgerHandle base = LedgerHandle.base(s);
      assertArrayEquals(val(100), base.get(txId(1), 0).orElseThrow());
      assertArrayEquals(val(200), base.get(txId(2), 0).orElseThrow());
      assertTrue(base.get(txId(9), 0).isEmpty(), "absent key");
      assertEquals(0, base.depth());
    }
  }

  @Test
  void layerShadowsSettledAndTombstonesHide(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore s = settledWith12(dir)) {
      LedgerHandle base = LedgerHandle.base(s);
      LedgerHandle h =
          base.apply(
              Map.of(
                  key(1, 0),
                  UtxoLookup.TOMBSTONE, // spend the settled output
                  key(3, 0),
                  new UtxoLookup.Present(val(300))), // create a fresh one
              10);
      assertTrue(h.get(txId(1), 0).isEmpty(), "settled output spent in a layer is hidden");
      assertArrayEquals(val(300), h.get(txId(3), 0).orElseThrow(), "created in the layer");
      assertArrayEquals(val(200), h.get(txId(2), 0).orElseThrow(), "untouched settled output");
      assertEquals(1, h.depth());
      // the parent (base) is immutable — unaffected by the successor's layer.
      assertArrayEquals(val(100), base.get(txId(1), 0).orElseThrow());
      assertTrue(base.get(txId(3), 0).isEmpty());
    }
  }

  @Test
  void newestLayerWins(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore s = settledWith12(dir)) {
      LedgerHandle h1 =
          LedgerHandle.base(s).apply(Map.of(key(3, 0), new UtxoLookup.Present(val(300))), 10);
      LedgerHandle h2 = h1.apply(Map.of(key(3, 0), new UtxoLookup.Present(val(999))), 11);
      assertArrayEquals(val(999), h2.get(txId(3), 0).orElseThrow(), "newest layer wins");
      assertArrayEquals(val(300), h1.get(txId(3), 0).orElseThrow(), "h1 unchanged (immutable)");
      assertEquals(2, h2.depth());
    }
  }

  @Test
  void forkIsIndependentAndLeavesTheParentUntouched(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore s = settledWith12(dir)) {
      LedgerHandle base = LedgerHandle.base(s);
      // Two successors of the SAME handle (an O(1) fork) diverge independently.
      LedgerHandle a = base.apply(Map.of(key(5, 0), new UtxoLookup.Present(val(5))), 10);
      LedgerHandle b = base.apply(Map.of(key(5, 0), new UtxoLookup.Present(val(6))), 10);
      assertArrayEquals(val(5), a.get(txId(5), 0).orElseThrow());
      assertArrayEquals(val(6), b.get(txId(5), 0).orElseThrow());
      assertTrue(base.get(txId(5), 0).isEmpty(), "the shared parent is unaffected by either fork");
    }
  }

  @Test
  void differentialAgainstReferenceOverRandomDiffs(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore s = settledWith12(dir)) {
      LedgerHandle h = LedgerHandle.base(s);
      // The expected live view: present value or absent (spent/never-created). Seed with settled.
      Map<UtxoKey, byte[]> ref = new HashMap<>();
      ref.put(key(1, 0), val(100));
      ref.put(key(2, 0), val(200));
      Random rnd = new Random(7);
      int pool = 40;
      for (int op = 1; op <= 2000; op++) {
        Map<UtxoKey, UtxoLookup> diff = new HashMap<>();
        int changes = 1 + rnd.nextInt(4);
        for (int c = 0; c < changes; c++) {
          UtxoKey k = key(rnd.nextInt(pool), rnd.nextInt(2));
          if (rnd.nextBoolean()) {
            byte[] v = val(op * 31 + c);
            diff.put(k, new UtxoLookup.Present(v));
            ref.put(k, v);
          } else {
            diff.put(k, UtxoLookup.TOMBSTONE);
            ref.remove(k);
          }
        }
        h = h.apply(diff, op);
        if (op % 100 == 0) {
          // cross-check every pooled key + the two settled ones against the reference.
          for (int id = 0; id < pool; id++) {
            for (int ix = 0; ix < 2; ix++) {
              UtxoKey k = key(id, ix);
              Optional<byte[]> got = h.get(k.txId(), k.ix());
              byte[] exp = ref.get(k);
              if (exp == null) {
                assertTrue(got.isEmpty(), "expected absent at op " + op + " key " + k);
              } else {
                assertArrayEquals(exp, got.orElseThrow(), "value at op " + op + " key " + k);
              }
            }
          }
        }
      }
      assertEquals(2000, h.depth());
    }
  }

  /**
   * The live view over keys 0..n (ix 0) as hex (or "absent") — content-comparable across handles.
   */
  private static Map<UtxoKey, String> snapshot(LedgerHandle h, int n) {
    Map<UtxoKey, String> m = new HashMap<>();
    for (int id = 0; id <= n; id++) {
      m.put(
          key(id, 0),
          h.get(txId(id), 0).map(b -> java.util.HexFormat.of().formatHex(b)).orElse("absent"));
    }
    return m;
  }

  @Test
  void foldThroughSettlesLayersIntoTheStoreAndKeepsReads(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore s = settledWith12(dir)) {
      LedgerHandle h =
          LedgerHandle.base(s)
              .apply(
                  Map.of(
                      key(3, 0), new UtxoLookup.Present(val(300)), key(1, 0), UtxoLookup.TOMBSTONE),
                  10)
              .apply(Map.of(key(4, 0), new UtxoLookup.Present(val(400))), 11)
              .apply(Map.of(key(5, 0), new UtxoLookup.Present(val(500))), 12)
              .apply(Map.of(key(6, 0), new UtxoLookup.Present(val(600))), 13);
      assertEquals(4, h.depth());
      Map<UtxoKey, String> before = snapshot(h, 7);

      LedgerHandle folded = h.foldThrough(11); // settle slots 10 + 11
      assertEquals(2, folded.depth(), "only the slot-12/13 layers survive as volatile");
      assertEquals(before, snapshot(folded, 7), "reads are unchanged after folding settled layers");
      // the folded changes are now directly in the settled store
      assertArrayEquals(val(300), s.get(txId(3), 0).orElseThrow());
      assertTrue(s.get(txId(1), 0).isEmpty(), "the spent settled output is gone from the store");
    }
  }

  @Test
  void periodicFoldingBoundsTheVolatileChain(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore s = settledWith12(dir)) {
      LedgerHandle h = LedgerHandle.base(s);
      int window = 100; // keep ~k volatile layers
      for (int slot = 1; slot <= 1000; slot++) {
        h = h.apply(Map.of(key(slot % 500 + 10, 0), new UtxoLookup.Present(val(slot))), slot);
        if (slot % 50 == 0) {
          h = h.foldThrough(slot - window);
        }
        assertTrue(
            h.depth() <= window + 50,
            "chain bounded at slot " + slot + " (depth " + h.depth() + ")");
      }
    }
  }

  @Test
  void foldThroughBelowAllLayersIsIdentity(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore s = settledWith12(dir)) {
      LedgerHandle h =
          LedgerHandle.base(s).apply(Map.of(key(3, 0), new UtxoLookup.Present(val(300))), 10);
      org.junit.jupiter.api.Assertions.assertSame(
          h, h.foldThrough(5), "nothing at or below slot 5 to settle → the same handle");
    }
  }

  @Test
  void truncateToDropsNewerLayers(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore s = settledWith12(dir)) {
      LedgerHandle h =
          LedgerHandle.base(s)
              .apply(Map.of(key(3, 0), new UtxoLookup.Present(val(300))), 10)
              .apply(Map.of(key(4, 0), new UtxoLookup.Present(val(400))), 11)
              .apply(Map.of(key(5, 0), new UtxoLookup.Present(val(500))), 12)
              .apply(Map.of(key(6, 0), new UtxoLookup.Present(val(600))), 13);

      LedgerHandle rolled = h.truncateTo(11); // drop slots 12, 13
      assertEquals(2, rolled.depth());
      assertArrayEquals(val(300), rolled.get(txId(3), 0).orElseThrow());
      assertArrayEquals(val(400), rolled.get(txId(4), 0).orElseThrow());
      assertTrue(rolled.get(txId(5), 0).isEmpty(), "the slot-12 create is dropped");
      assertTrue(rolled.get(txId(6), 0).isEmpty(), "the slot-13 create is dropped");

      // h itself is immutable — unchanged by the rollback.
      assertArrayEquals(val(500), h.get(txId(5), 0).orElseThrow());
      // below every volatile layer → the base handle (reads go straight to settled).
      assertEquals(0, h.truncateTo(5).depth());
      assertTrue(h.truncateTo(5).get(txId(3), 0).isEmpty());
      // at/above the head → the same handle (nothing to drop).
      org.junit.jupiter.api.Assertions.assertSame(h, h.truncateTo(13));
      org.junit.jupiter.api.Assertions.assertSame(h, h.truncateTo(100));
    }
  }

  @Test
  void volatileNetIsTheNewestWinsMergeOfAllLayers(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore s = settledWith12(dir)) {
      LedgerHandle h =
          LedgerHandle.base(s)
              .apply(
                  Map.of(
                      key(3, 0), new UtxoLookup.Present(val(300)), key(1, 0), UtxoLookup.TOMBSTONE),
                  10)
              .apply(Map.of(key(4, 0), new UtxoLookup.Present(val(400))), 11)
              .apply(Map.of(key(3, 0), UtxoLookup.TOMBSTONE), 12); // spend the slot-10 create

      Map<UtxoKey, UtxoLookup> net = h.volatileNet();
      assertEquals(UtxoLookup.TOMBSTONE, net.get(key(3, 0)), "create-then-spend nets to Tombstone");
      assertEquals(UtxoLookup.TOMBSTONE, net.get(key(1, 0)), "the settled spend");
      assertArrayEquals(val(400), ((UtxoLookup.Present) net.get(key(4, 0))).value());
      assertTrue(!net.containsKey(key(9, 0)), "an untouched key is absent from the net");
      // the net agrees with per-key lookup.
      assertTrue(h.get(txId(3), 0).isEmpty());
      assertArrayEquals(val(400), h.get(txId(4), 0).orElseThrow());
    }
  }
}
