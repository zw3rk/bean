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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.EbForge;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits;
import com.zw3rk.bean.node.forge.ForgeEbComposition.Bound;
import com.zw3rk.bean.node.forge.ForgeEbComposition.Draw;
import com.zw3rk.bean.node.forge.ForgeEbComposition.Policy;
import com.zw3rk.bean.node.forge.ForgeEbComposition.Selection;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The joint (count, bytes) sweep: {@link ForgeEbComposition#drawJointFor} covers the region the
 * live Leios limits allow, and the {@link Policy#JOINT} walk hits a drawn point on mixed-size
 * mempools without ever crossing a limit or breaking the ancestor and pass-state order.
 */
class ForgeEbJointTest {

  /** The live magic-164 limits: maxEndorserBlockTxsSize and the W41 references capacity. */
  private static final long SIZE_EB_TX = 2_000_000L;

  private static final long REFS = EbForge.w41ReferencesCapacity(308_000L);

  private static final long HARD_MAX =
      ForgeEbComposition.maxTxsFor(LeiosResourceLimits.MAX_TXS_PER_EB, REFS);

  private record Item(String id, long size, List<String> deps, boolean passState) {}

  private static Selection<Item> joint(List<Item> items, long n, long b, long refs) {
    return ForgeEbComposition.select(
        items,
        Policy.JOINT,
        n,
        b,
        refs,
        Item::size,
        i -> List.of(i.id()),
        Item::deps,
        i -> List.of(),
        i -> List.of(),
        Item::passState);
  }

  /**
   * A flood-like mempool: mostly minimal payments (220-236 B), a band of mid-size transactions and
   * a band of near-maxTxSize ones, with spend chains and a pass-state chain sprinkled in.
   */
  private static List<Item> mempool(Random r, int small, int mid, int large) {
    List<Item> items = new ArrayList<>();
    int total = small + mid + large;
    List<Long> sizes = new ArrayList<>(total);
    for (int i = 0; i < small; i++) {
      sizes.add(220L + r.nextInt(17));
    }
    for (int i = 0; i < mid; i++) {
      sizes.add(600L + r.nextInt(5_000));
    }
    for (int i = 0; i < large; i++) {
      sizes.add(12_000L + r.nextInt(4_385));
    }
    java.util.Collections.shuffle(sizes, r);
    for (int i = 0; i < total; i++) {
      List<String> deps = new ArrayList<>();
      if (i > 0 && r.nextInt(10) == 0) {
        deps.add("t" + r.nextInt(i)); // a chained spend
      }
      items.add(new Item("t" + i, sizes.get(i), deps, r.nextInt(50) == 0));
    }
    return items;
  }

  /** Every hard rule a selection must keep, whatever it aimed at. */
  private static void assertSafe(List<Item> all, Selection<Item> s, long n, long b, long refs) {
    Set<String> seen = new HashSet<>();
    long bytes = 0;
    long refBytes = 0;
    int lastPass = -1;
    List<String> passOrder = new ArrayList<>();
    for (Item i : all) {
      if (i.passState()) {
        passOrder.add(i.id());
      }
    }
    for (Item i : s.items()) {
      for (String d : i.deps()) {
        assertTrue(seen.contains(d), i.id() + " before its parent " + d);
      }
      assertTrue(seen.add(i.id()), "no duplicates");
      bytes += i.size();
      refBytes += EbForge.referenceBytes(i.size());
      if (i.passState()) {
        int at = passOrder.indexOf(i.id());
        assertEquals(lastPass + 1, at, "pass-state txs are a prefix of their mempool order");
        lastPass = at;
      }
    }
    assertEquals(bytes, s.bytes(), "reported bytes are the items' sum");
    assertTrue(b <= 0 || bytes <= b, "bytes " + bytes + " > target " + b);
    assertTrue(n <= 0 || s.items().size() <= n, "txs " + s.items().size() + " > target " + n);
    assertTrue(refs <= 0 || refBytes <= refs, "refs " + refBytes + " > " + refs);
    assertTrue(bytes <= SIZE_EB_TX || b > SIZE_EB_TX, "within sizeEbTx");
  }

  // ── parsing ──────────────────────────────────────────────────────────────────────────────────

  @Test
  void jointIsOptInAndLeavesMixedAlone() {
    assertEquals(null, ForgeEbComposition.parse(null, null, null, null, "1"));
    assertEquals(null, ForgeEbComposition.parse(null, null, "bogus", null, "1"));
    ForgeEbComposition j = ForgeEbComposition.parse(null, "mixed", "joint", null, "1");
    assertNotNull(j);
    assertTrue(j.joint());
    assertFalse(j.mixed(), "joint replaces the mixed policy draw");
    assertEquals(ForgeEbComposition.DEFAULT_JOINT_MIN_TX, j.jointMinTx());
    assertEquals(ForgeEbComposition.DEFAULT_JOINT_MAX_TX, j.jointMaxTx());
    ForgeEbComposition t = ForgeEbComposition.parse("64-8500", null, "JOINT", "230-15000", "1");
    assertEquals(230L, t.jointMinTx());
    assertEquals(15_000L, t.jointMaxTx());
    ForgeEbComposition m = ForgeEbComposition.parse("64-8500", "mixed", null, "230-15000", "1");
    assertFalse(m.joint());
    assertTrue(m.mixed());
    // Same seed, no joint: the mixed draws are the pre-joint ones.
    ForgeEbComposition old = ForgeEbComposition.parse("64-8500", "mixed", "5");
    ForgeEbComposition neu = ForgeEbComposition.parse("64-8500", "mixed", null, null, "5");
    for (long slot = 0; slot < 500; slot++) {
      assertEquals(old.drawFor(slot, 13_888), neu.drawFor(slot, 13_888));
    }
    assertFalse(
        neu.prometheus().contains("joint"), "no joint metric lines unless joint is configured");
  }

  @Test
  void theBootFragmentNamesTheJointMode() {
    String[] keys = {
      ForgeEbComposition.COUNT_PROPERTY,
      ForgeEbComposition.SELECTION_PROPERTY,
      ForgeEbComposition.COMPOSITION_PROPERTY,
      ForgeEbComposition.JOINT_TX_BYTES_PROPERTY
    };
    String[] saved = new String[keys.length];
    for (int i = 0; i < keys.length; i++) {
      saved[i] = System.getProperty(keys[i]);
      System.clearProperty(keys[i]);
    }
    try {
      System.setProperty(ForgeEbComposition.COMPOSITION_PROPERTY, "joint");
      assertEquals(
          " ebTxCountRange=off ebComposition=joint ebJointTxBytes=220-16384",
          ForgeEbComposition.describeConfigured());
    } finally {
      for (int i = 0; i < keys.length; i++) {
        if (saved[i] == null) {
          System.clearProperty(keys[i]);
        } else {
          System.setProperty(keys[i], saved[i]);
        }
      }
    }
  }

  @Test
  void theLogFieldsAddTheByteTargetOnlyWhenDrawn() {
    assertEquals(
        " targetTxs=500 targetBytes=1500000 policy=joint meanTx=3000 bound=txs",
        ForgeEbComposition.logFields(500, 1_500_000, "joint", 500, 1_500_000, "txs"));
    assertEquals(
        ForgeEbComposition.logFields(737, "largest-first", 4, 1000, "refs"),
        ForgeEbComposition.logFields(737, 0, "largest-first", 4, 1000, "refs"));
  }

  // ── the draw ─────────────────────────────────────────────────────────────────────────────────

  @Test
  void theCountCeilingIsTheReferencesLimitForMinimalTxs() {
    ForgeEbComposition c = ForgeEbComposition.parse(null, null, "joint", null, "1");
    // 307,995 reference bytes / 36 per 220-byte tx.
    assertEquals(REFS / 36, c.jointMaxTxs(HARD_MAX, REFS, SIZE_EB_TX));
    assertTrue(c.jointMaxTxs(HARD_MAX, REFS, SIZE_EB_TX) > 8_500);
    // A count range caps it; a small byte ceiling caps it to what minimal txs fill.
    ForgeEbComposition r = ForgeEbComposition.parse("64-8500", null, "joint", null, "1");
    assertEquals(8_500L, r.jointMaxTxs(HARD_MAX, REFS, SIZE_EB_TX));
    assertEquals(1_000_000L / 220, c.jointMaxTxs(HARD_MAX, REFS, 1_000_000L));
  }

  @Test
  void drawsCoverTheWholeFeasibleRegion() {
    ForgeEbComposition c = ForgeEbComposition.parse(null, null, "joint", null, "42");
    long nMax = c.jointMaxTxs(HARD_MAX, REFS, SIZE_EB_TX);
    int draws = 30_000;
    // A coarse grid: 8 log-count bins x 10 byte bins of 200 KB.
    int nb = 8;
    int bb = 10;
    int[][] hits = new int[nb][bb];
    int above5000 = 0;
    int above5000Near2Mb = 0;
    int near2Mb = 0;
    for (long slot = 0; slot < draws; slot++) {
      Draw d = c.drawJointFor(slot, HARD_MAX, REFS, SIZE_EB_TX);
      assertEquals(d, c.drawJointFor(slot, HARD_MAX, REFS, SIZE_EB_TX), "once per slot");
      assertEquals(Policy.JOINT, d.policy());
      long n = d.targetTxs();
      long b = d.targetBytes();
      assertTrue(n >= 1 && n <= nMax, "count " + n);
      assertTrue(b >= n * 220 && b <= Math.min(SIZE_EB_TX, n * 16_384), n + " txs, " + b + " B");
      int ni = (int) Math.min(nb - 1, Math.floor(Math.log(n) / Math.log(nMax + 1.0) * nb));
      int bi = (int) Math.min(bb - 1, b / 200_000);
      hits[ni][bi]++;
      if (n > 5_000) {
        above5000++;
        if (b >= 1_950_000) {
          above5000Near2Mb++;
        }
      }
      if (b >= 1_950_000) {
        near2Mb++;
      }
    }
    assertEquals(draws, c.jointDraws());
    assertEquals(draws, c.policyDraws(Policy.JOINT));
    // log-uniform count: the share above 5,000 is ln(nMax/5000)/ln(nMax), about 6 %.
    double expected = Math.log(nMax / 5_000.0) / Math.log(nMax);
    assertTrue(
        Math.abs(above5000 / (double) draws - expected) < 0.015,
        "share above 5,000 txs " + above5000 / (double) draws + " vs " + expected);
    assertTrue(above5000Near2Mb > 50, "high count near 2 MB: " + above5000Near2Mb);
    assertTrue(near2Mb > 300, "near 2 MB: " + near2Mb);
    // Every grid cell that lies wholly inside the region is sampled.
    for (int ni = 0; ni < nb; ni++) {
      long nLo = (long) Math.ceil(Math.pow(nMax + 1.0, ni / (double) nb));
      long nHi = (long) Math.floor(Math.pow(nMax + 1.0, (ni + 1) / (double) nb));
      for (int bi = 0; bi < bb; bi++) {
        long bLo = bi * 200_000L;
        long bHi = (bi + 1) * 200_000L;
        boolean inside =
            nLo <= nHi && bLo >= nHi * 220 && bHi <= Math.min(SIZE_EB_TX, nLo * 16_384);
        if (inside) {
          assertTrue(
              hits[ni][bi] > 0, "cell n~[" + nLo + "," + nHi + "] b~[" + bLo + "," + bHi + ")");
        }
      }
    }
  }

  @Test
  void aCountRangeBoundsTheJointCount() {
    ForgeEbComposition c = ForgeEbComposition.parse("64-8500", null, "joint", null, "3");
    for (long slot = 0; slot < 5_000; slot++) {
      long n = c.drawJointFor(slot, HARD_MAX, REFS, SIZE_EB_TX).targetTxs();
      assertTrue(n >= 64 && n <= 8_500, "count " + n);
    }
  }

  // ── the walk ─────────────────────────────────────────────────────────────────────────────────

  @Test
  void theWalkHitsFixedPointsAcrossTheRegion() {
    List<Item> pool = mempool(new Random(7), 9_000, 400, 300);
    long[][] points = {
      {64, 20_000},
      {64, 900_000},
      {100, 1_500_000},
      {500, 2_000_000},
      {2_000, 1_000_000},
      {2_000, 2_000_000},
      {5_000, 1_600_000},
      {8_000, 1_850_000},
      {8_500, 2_000_000},
    };
    for (long[] p : points) {
      long n = p[0];
      long b = p[1];
      Selection<Item> s = joint(pool, n, b, REFS);
      assertSafe(pool, s, n, b, REFS);
      assertEquals(n, s.items().size(), "count at " + n + "/" + b + ": " + s.bound());
      assertTrue(
          b - s.bytes() <= 16_384,
          "bytes at " + n + "/" + b + ": " + s.bytes() + " bound=" + s.bound());
      assertEquals(Bound.TXS, s.bound());
    }
  }

  @Test
  void drawnPointsAreHitOnAMixedMempoolAndNeverCrossALimit() {
    ForgeEbComposition c = ForgeEbComposition.parse(null, null, "joint", null, "11");
    List<Item> pool = mempool(new Random(13), 9_000, 400, 300);
    int trials = 300;
    int hit = 0;
    for (long slot = 0; slot < trials; slot++) {
      Draw d = c.drawJointFor(slot, HARD_MAX, REFS, SIZE_EB_TX);
      Selection<Item> s = joint(pool, d.targetTxs(), d.targetBytes(), REFS);
      assertSafe(pool, s, d.targetTxs(), d.targetBytes(), REFS);
      boolean countHit = s.items().size() >= 0.98 * d.targetTxs();
      boolean bytesHit = d.targetBytes() - s.bytes() <= 16_384;
      if (countHit && bytesHit) {
        hit++;
      }
    }
    // The misses are points on the minimal-size edge (B close to N x 220 B) that 220-236 B txs
    // cannot reach exactly; the walk then stops at the bytes, short on count.
    assertTrue(hit >= 0.85 * trials, "hit " + hit + "/" + trials);
  }

  @Test
  void theWalkNamesTheBoundThatStoppedIt() {
    List<Item> smalls = new ArrayList<>();
    for (int i = 0; i < 100; i++) {
      smalls.add(new Item("s" + i, 250, List.of(), false));
    }
    // Too few txs in the mempool for the count.
    assertEquals(Bound.MEMPOOL, joint(smalls, 500, 2_000_000, 0).bound());
    // The bytes run out before the count: 40 x 250 = 10,000.
    Selection<Item> b = joint(smalls, 90, 10_000, 0);
    assertEquals(40, b.items().size());
    assertEquals(Bound.BYTES, b.bound());
    // The references capacity: 36 bytes per 250-byte tx, room for 10.
    Selection<Item> r = joint(smalls, 90, 2_000_000, 36 * 10 + 5);
    assertEquals(10, r.items().size());
    assertEquals(Bound.REFS, r.bound());
    // The count.
    assertEquals(Bound.TXS, joint(smalls, 30, 2_000_000, 0).bound());
  }

  @Test
  void aChildWaitsForItsLargeParentAndAnUntakenParentKeepsItOut() {
    // The parent is far from the wanted mean; its small children only become ready once it is
    // taken, and when it does not fit they are never taken.
    List<Item> items = new ArrayList<>();
    items.add(new Item("big", 15_000, List.of(), false));
    for (int i = 0; i < 5; i++) {
      items.add(new Item("kid" + i, 230, List.of("big"), false));
    }
    for (int i = 0; i < 20; i++) {
      items.add(new Item("free" + i, 230, List.of(), false));
    }
    Selection<Item> without = joint(items, 25, 10_000, 0);
    assertSafe(items, without, 25, 10_000, 0);
    assertTrue(without.items().stream().noneMatch(i -> i.id().startsWith("kid")));
    Selection<Item> with = joint(items, 25, 30_000, 0);
    assertSafe(items, with, 25, 30_000, 0);
    assertTrue(with.items().stream().anyMatch(i -> i.id().equals("big")));
  }

  /** A candidate with exact spent and read-only inputs (reference inputs, collateral). */
  private record Io(String id, long size, List<String> spends, List<String> reads) {}

  private static Selection<Io> jointIo(List<Io> items, long n, long b) {
    return ForgeEbComposition.select(
        items,
        Policy.JOINT,
        n,
        b,
        0,
        Io::size,
        i -> List.of(i.id()),
        i -> List.of(),
        Io::spends,
        Io::reads,
        i -> false);
  }

  @Test
  void aReaderPrecedesTheLaterSpenderOfItsInputUnderTheJointWalk() {
    // The reader is far from the wanted mean and the spender right on it, but the spender may only
    // follow the reader; when the reader does not fit, the spender is never taken.
    Io reader = new Io("reader", 15_000, List.of("a#0"), List.of("x#0"));
    Io spender = new Io("spender", 230, List.of("x#0"), List.of());
    List<Io> items = new ArrayList<>(List.of(reader, spender));
    for (int i = 0; i < 10; i++) {
      items.add(new Io("free" + i, 230, List.of("f" + i + "#0"), List.of()));
    }
    Selection<Io> tight = jointIo(items, 11, 5_000);
    assertTrue(tight.items().stream().noneMatch(i -> i.id().equals("spender")), ids(tight));
    assertTrue(tight.items().stream().noneMatch(i -> i.id().equals("reader")));
    Selection<Io> roomy = jointIo(items, 12, 20_000);
    List<String> order = roomy.items().stream().map(Io::id).toList();
    assertTrue(order.contains("spender"), order.toString());
    assertTrue(order.indexOf("reader") < order.indexOf("spender"), order.toString());
  }

  private static String ids(Selection<Io> s) {
    return s.items().stream().map(Io::id).toList().toString();
  }

  @Test
  void aReferenceThatDoesNotFitFallsBackToTheSmallestReadyTx() {
    // 300 B costs 37 reference bytes, 100 B and 120 B cost 36. Room for two 36-byte references.
    Item a = new Item("a", 300, List.of(), false);
    Item b = new Item("b", 100, List.of(), false);
    Item c = new Item("c", 120, List.of(), false);
    assertEquals(37L, EbForge.referenceBytes(300));
    assertEquals(36L, EbForge.referenceBytes(100));
    Selection<Item> s = joint(List.of(a, b, c), 2, 420, 72);
    // Step 1 wants 210: c (120) and a (300) tie, the smaller wins. Step 2 wants 300 = a, whose
    // reference no longer fits; b's does.
    assertEquals(List.of("c", "b"), s.items().stream().map(Item::id).toList());
    assertEquals(Bound.TXS, s.bound());
    // Nothing smaller fits either: the references bound.
    Selection<Item> none = joint(List.of(a, c), 2, 420, 72);
    assertEquals(1, none.items().size());
    assertEquals(Bound.REFS, none.bound());
  }
}
