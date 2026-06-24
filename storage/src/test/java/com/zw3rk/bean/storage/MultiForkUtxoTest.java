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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The L2.3 C1–C4 multi-fork gate (ADR-0023): {@link MultiForkUtxo} keeps a {@link LedgerHandle} per
 * candidate over one shared settled backing. A {@code fork} is an independent O(1) copy, an {@code
 * adopt} (chain-selection switching forks) is an O(1) pointer swap that yields exactly the view a
 * rollback-replay of the winning branch would, and {@code foldThrough} settles the shared prefix
 * once while preserving every fork's reads. The randomized differential pins each candidate's
 * handle against an independent per-fork reference map across fork/apply/adopt/prune.
 */
final class MultiForkUtxoTest {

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
    s.flush(5);
    return s;
  }

  @Test
  void forkAdoptIsAnIndependentOOneSwitch(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore s = settledWith12(dir)) {
      MultiForkUtxo m = new MultiForkUtxo(s, "root");
      m.apply("root", Map.of(key(3, 0), new UtxoLookup.Present(val(300))), 10); // common prefix
      m.fork("root", "A");
      m.fork("root", "B");
      m.apply("A", Map.of(key(4, 0), new UtxoLookup.Present(val(400))), 11);
      m.apply(
          "B",
          Map.of(key(3, 0), UtxoLookup.TOMBSTONE, key(5, 0), new UtxoLookup.Present(val(500))),
          11);

      m.adopt("A"); // selected = root + A's branch
      assertArrayEquals(val(300), m.selected().get(txId(3), 0).orElseThrow());
      assertArrayEquals(val(400), m.selected().get(txId(4), 0).orElseThrow());
      assertTrue(m.selected().get(txId(5), 0).isEmpty());

      m.adopt("B"); // O(1) switch = root + B's branch (what a rollback-replay would yield)
      assertTrue(m.selected().get(txId(3), 0).isEmpty(), "B spent (3,0)");
      assertArrayEquals(val(500), m.selected().get(txId(5), 0).orElseThrow());
      assertTrue(m.selected().get(txId(4), 0).isEmpty(), "A's create is not on B");

      // A remains independent of the switch + of B's divergence.
      assertArrayEquals(val(300), m.handle("A").get(txId(3), 0).orElseThrow());
      assertArrayEquals(val(400), m.handle("A").get(txId(4), 0).orElseThrow());
      m.prune("A");
      assertEquals(2, m.forkCount()); // root + B
    }
  }

  @Test
  void foldThroughSettlesTheCommonPrefixAndPreservesEveryForkReads(@TempDir Path dir)
      throws Exception {
    try (LsmUtxoStore s = settledWith12(dir)) {
      MultiForkUtxo m = new MultiForkUtxo(s, "root");
      m.apply("root", Map.of(key(3, 0), new UtxoLookup.Present(val(300))), 10);
      m.apply("root", Map.of(key(4, 0), new UtxoLookup.Present(val(400))), 11);
      m.fork("root", "A"); // both share the slot-10/11 prefix
      m.apply("root", Map.of(key(5, 0), new UtxoLookup.Present(val(500))), 12);
      m.apply("A", Map.of(key(6, 0), new UtxoLookup.Present(val(600))), 12);
      m.adopt("root");

      m.foldThrough(11); // settle the shared ≤11 prefix into the backing, once

      // Reads are preserved on BOTH forks (the prefix now resolves through the settled backing).
      assertArrayEquals(val(300), m.handle("root").get(txId(3), 0).orElseThrow());
      assertArrayEquals(val(400), m.handle("root").get(txId(4), 0).orElseThrow());
      assertArrayEquals(val(500), m.handle("root").get(txId(5), 0).orElseThrow());
      assertArrayEquals(val(300), m.handle("A").get(txId(3), 0).orElseThrow());
      assertArrayEquals(val(600), m.handle("A").get(txId(6), 0).orElseThrow());
      assertTrue(m.handle("A").get(txId(5), 0).isEmpty(), "root's slot-12 create is not on A");
      assertEquals(1, m.handle("root").depth(), "only the slot-12 layer survives");
      assertEquals(1, m.handle("A").depth());
      assertArrayEquals(val(300), s.get(txId(3), 0).orElseThrow(), "settled into the backing");
    }
  }

  @Test
  void differentialAgainstPerForkReferenceOverForkApplyAdopt(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore s = settledWith12(dir)) {
      MultiForkUtxo m = new MultiForkUtxo(s, "f0");
      Map<Object, Map<UtxoKey, byte[]>> ref = new HashMap<>();
      Map<UtxoKey, byte[]> seed = new HashMap<>();
      seed.put(key(1, 0), val(100));
      seed.put(key(2, 0), val(200));
      ref.put("f0", seed);
      List<Object> ids = new ArrayList<>(List.of("f0"));
      Random rnd = new Random(11);
      int pool = 30;
      long slot = 10;
      int nextFork = 1;

      for (int op = 1; op <= 1500; op++) {
        int c = rnd.nextInt(100);
        if (c < 62) { // apply to a random fork
          Object f = ids.get(rnd.nextInt(ids.size()));
          Map<UtxoKey, UtxoLookup> diff = new HashMap<>();
          Map<UtxoKey, byte[]> r = ref.get(f);
          int changes = 1 + rnd.nextInt(3);
          for (int i = 0; i < changes; i++) {
            UtxoKey k = key(rnd.nextInt(pool), rnd.nextInt(2));
            if (rnd.nextBoolean()) {
              byte[] v = val(op * 17 + i);
              diff.put(k, new UtxoLookup.Present(v));
              r.put(k, v);
            } else {
              diff.put(k, UtxoLookup.TOMBSTONE);
              r.remove(k);
            }
          }
          m.apply(f, diff, slot++);
        } else if (c < 78 && ids.size() < 7) { // fork
          Object parent = ids.get(rnd.nextInt(ids.size()));
          Object child = "f" + (nextFork++);
          m.fork(parent, child);
          ref.put(child, new HashMap<>(ref.get(parent))); // shares the parent's view
          ids.add(child);
        } else if (c < 90) { // adopt
          m.adopt(ids.get(rnd.nextInt(ids.size())));
        } else if (ids.size() > 1) { // prune a non-selected fork
          Object f = ids.get(rnd.nextInt(ids.size()));
          if (!f.equals(m.selectedId())) {
            m.prune(f);
            ref.remove(f);
            ids.remove(f);
          }
        }

        if (op % 50 == 0) {
          for (Object f : ids) {
            assertReads(m.handle(f), ref.get(f), pool, "fork " + f + " op " + op);
          }
          // the selected fork is among `ids`, so it is cross-checked too; confirm the pointer.
          assertReads(m.selected(), ref.get(m.selectedId()), pool, "selected op " + op);
        }
      }
    }
  }

  // ---- D4: bound the speculative-handle memory --------------------------------

  /**
   * D4 — the safe-anchor computation. {@link MultiForkUtxo#minCommonSettledSlot} is the deepest
   * slot every live fork still shares with the selected fork (by layer identity), i.e. the highest
   * slot it is safe to settle. Below it, all forks agree; at/above it, at least one fork diverges
   * and must keep its own layers. Here root + A share the slot-10/11 prefix and diverge only at
   * slot 12, so the safe anchor is 11 regardless of how high the selected fork has since grown.
   */
  @Test
  void minCommonSettledSlotIsTheDeepestSharedPrefix(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore s = settledWith12(dir)) {
      MultiForkUtxo m = new MultiForkUtxo(s, "root");
      m.apply("root", Map.of(key(3, 0), new UtxoLookup.Present(val(300))), 10);
      m.apply("root", Map.of(key(4, 0), new UtxoLookup.Present(val(400))), 11);
      m.fork("root", "A"); // both share the slot-10/11 prefix
      m.apply("root", Map.of(key(5, 0), new UtxoLookup.Present(val(500))), 12);
      m.apply("root", Map.of(key(7, 0), new UtxoLookup.Present(val(700))), 13);
      m.apply("A", Map.of(key(6, 0), new UtxoLookup.Present(val(600))), 12); // A diverges at 12
      m.adopt("root");

      // The forks share layers <=11 by identity; 12+ are per-fork. So 11 is the deepest safe
      // anchor.
      assertEquals(11, m.minCommonSettledSlot(), "deepest slot shared by every live fork");
    }
  }

  /**
   * D4 (-) — settling past a live fork's anchor is clamped, never applied. {@link
   * MultiForkUtxo#settleTo} settles only as far as {@link MultiForkUtxo#minCommonSettledSlot}
   * permits and returns the slot actually settled, so a too-ambitious request (slot 12, which A has
   * NOT settled — it diverged there) silently clamps to 11. The divergent fork keeps its own
   * slot-12 layer and every fork's reads are preserved.
   */
  @Test
  void settleToClampsToTheSafeAnchorAndNeverCutsALiveForksDivergentLayers(@TempDir Path dir)
      throws Exception {
    try (LsmUtxoStore s = settledWith12(dir)) {
      MultiForkUtxo m = new MultiForkUtxo(s, "root");
      m.apply("root", Map.of(key(3, 0), new UtxoLookup.Present(val(300))), 10);
      m.apply("root", Map.of(key(4, 0), new UtxoLookup.Present(val(400))), 11);
      m.fork("root", "A");
      m.apply("root", Map.of(key(5, 0), new UtxoLookup.Present(val(500))), 12); // root's slot 12
      m.apply(
          "A", Map.of(key(6, 0), new UtxoLookup.Present(val(600))), 12); // A's DIFFERENT slot 12
      m.adopt("root");

      // Request a settle through slot 12 — but A still needs its own slot-12 layer; clamp to 11.
      long settled = m.settleTo(12);
      assertEquals(11, settled, "clamped to the safe anchor — A's divergent slot 12 is not cut");

      // Both forks read correctly: the <=11 prefix now resolves through the backing; the per-fork
      // slot-12 layers are intact and independent.
      assertArrayEquals(val(300), m.handle("root").get(txId(3), 0).orElseThrow());
      assertArrayEquals(val(400), m.handle("root").get(txId(4), 0).orElseThrow());
      assertArrayEquals(val(500), m.handle("root").get(txId(5), 0).orElseThrow(), "root's slot 12");
      assertArrayEquals(val(600), m.handle("A").get(txId(6), 0).orElseThrow(), "A's slot 12");
      assertTrue(m.handle("A").get(txId(5), 0).isEmpty(), "root's slot 12 is not on A");
      assertEquals(1, m.handle("root").depth(), "only the slot-12 layer survives on root");
      assertEquals(1, m.handle("A").depth(), "only the slot-12 layer survives on A");
    }
  }

  /**
   * D4 — the heap/layer bound at high throughput. Stream MANY forks each with MANY applied layers
   * (here 20 forks x 60 layers = 1200 tx-applies, &gt;=1000 TPS), advancing a common prefix, then
   * settle through the safe anchor on a cadence. The retained layer count must stay bounded by the
   * volatile window (the divergence past the last settle), NOT grow with total throughput — proving
   * {@code foldThrough} actually drops settled layers rather than leaking them.
   */
  @Test
  void retainedLayersAreBoundedByTheVolatileWindowNotByThroughput(@TempDir Path dir)
      throws Exception {
    try (LsmUtxoStore s = settledWith12(dir)) {
      MultiForkUtxo m = new MultiForkUtxo(s, "main");
      int forks = 20;
      int layersPerFork = 60; // 20 * 60 = 1200 applies — a >=1000-tx burst across forks
      long slot = 10;
      int totalApplies = 0;
      int maxDepthEverSeen = 0;

      for (int f = 0; f < forks; f++) {
        // Advance the shared "main" line by a few common blocks, then settle the agreed prefix.
        for (int c = 0; c < 3; c++) {
          m.apply(
              "main",
              Map.of(key(1, totalApplies % 50), new UtxoLookup.Present(val((int) slot))),
              slot);
          slot++;
          totalApplies++;
        }
        long commonTip = slot - 1; // the newest fully-common slot on main

        // A fresh speculative fork diverges off main and applies its own burst of layers.
        Object spec = "spec-" + f;
        m.fork("main", spec);
        for (int i = 0; i < layersPerFork; i++) {
          m.apply(spec, Map.of(key(2, i % 50), new UtxoLookup.Present(val((int) slot))), slot);
          slot++;
          totalApplies++;
        }

        // The speculative fork loses: drop it (abandoned-line reclamation), then settle main's
        // agreed prefix. minCommonSettledSlot now equals main's tip (the only live fork is main).
        m.prune(spec);
        long settled = m.settleTo(m.minCommonSettledSlot());
        assertTrue(settled >= commonTip, "settled at least through the common prefix");

        maxDepthEverSeen = Math.max(maxDepthEverSeen, m.selected().depth());
        // The fork set is back to baseline (just "main") after each abandon+settle.
        assertEquals(1, m.forkCount(), "abandoned speculative fork reclaimed every round");
      }

      assertTrue(totalApplies >= 1000, "drove >=1000 tx-applies across forks: " + totalApplies);
      // The KEY bound: the retained volatile depth never approached total throughput. After each
      // settle the selected line collapses to (near) zero volatile layers — bounded by the window,
      // independent of the ~1200 applies streamed through it.
      assertTrue(
          m.selected().depth() <= 3,
          "retained layers bounded by the volatile window, not throughput; depth="
              + m.selected().depth());
      assertTrue(
          maxDepthEverSeen <= layersPerFork + 3,
          "selected-line depth never exceeded one fork's divergence window: " + maxDepthEverSeen);
    }
  }

  private static void assertReads(LedgerHandle h, Map<UtxoKey, byte[]> ref, int pool, String when) {
    for (int id = 0; id < pool; id++) {
      for (int ix = 0; ix < 2; ix++) {
        UtxoKey k = key(id, ix);
        Optional<byte[]> got = h.get(k.txId(), k.ix());
        byte[] exp = ref.get(k);
        if (exp == null) {
          assertTrue(got.isEmpty(), "expected absent " + when + " key " + k);
        } else {
          assertArrayEquals(exp, got.orElseThrow(), "value " + when + " key " + k);
        }
      }
    }
  }
}
