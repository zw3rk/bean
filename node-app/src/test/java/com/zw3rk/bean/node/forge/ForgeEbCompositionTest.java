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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.EbForge;
import com.zw3rk.bean.node.forge.ForgeEbComposition.Bound;
import com.zw3rk.bean.node.forge.ForgeEbComposition.Policy;
import com.zw3rk.bean.node.forge.ForgeEbComposition.Selection;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ForgeEbCompositionTest {

  /** A candidate: it creates {@code id}, spends from {@code deps}. */
  private record Item(
      String id,
      long size,
      List<String> deps,
      boolean passState,
      List<String> spends,
      List<String> reads) {
    Item(String id, long size) {
      this(id, size, List.of(), false, List.of(), List.of());
    }

    Item(String id, long size, List<String> deps) {
      this(id, size, deps, false, List.of(), List.of());
    }

    Item(String id, long size, List<String> deps, boolean passState) {
      this(id, size, deps, passState, List.of(), List.of());
    }
  }

  private static Selection<Item> select(
      List<Item> items, Policy p, long maxTxs, long maxBytes, long refs) {
    return ForgeEbComposition.select(
        items,
        p,
        maxTxs,
        maxBytes,
        refs,
        Item::size,
        i -> List.of(i.id()),
        Item::deps,
        i -> i.spends(),
        i -> i.reads(),
        Item::passState);
  }

  private static List<String> ids(Selection<Item> s) {
    return s.items().stream().map(Item::id).toList();
  }

  // ── parsing ──────────────────────────────────────────────────────────────────────────────────

  @Test
  void unsetOrMalformedIsOff() {
    assertNull(ForgeEbComposition.parse(null, null, null));
    assertNull(ForgeEbComposition.parse("", "fifo", null));
    assertNull(ForgeEbComposition.parse("abc", null, null));
    assertNull(ForgeEbComposition.parse("0-10", null, null));
    assertNull(ForgeEbComposition.parse("100-10", "fifo", null));
    assertNull(ForgeEbComposition.parse("64", null, null));
    assertNull(ForgeEbComposition.parse(null, "bogus", null));
    assertNotNull(ForgeEbComposition.parse("64-8500", null, "1"));
    assertNotNull(ForgeEbComposition.parse(null, "mixed", "1"));
    assertTrue(ForgeEbComposition.parse("64-8500", null, "1").hasCountRange());
    assertTrue(!ForgeEbComposition.parse(null, "mixed", "1").hasCountRange());
  }

  @Test
  void theBootFragmentIsEmptyWhenOff() {
    String c = System.getProperty(ForgeEbComposition.COUNT_PROPERTY);
    String s = System.getProperty(ForgeEbComposition.SELECTION_PROPERTY);
    try {
      System.clearProperty(ForgeEbComposition.COUNT_PROPERTY);
      System.clearProperty(ForgeEbComposition.SELECTION_PROPERTY);
      assertEquals("", ForgeEbComposition.describeConfigured());
      System.setProperty(ForgeEbComposition.COUNT_PROPERTY, "64-8500");
      assertEquals(" ebTxCountRange=64-8500 ebSelection=fifo", ForgeEbComposition.describeConfigured());
      System.setProperty(ForgeEbComposition.SELECTION_PROPERTY, "mixed");
      assertEquals(
          " ebTxCountRange=64-8500 ebSelection=mixed", ForgeEbComposition.describeConfigured());
    } finally {
      restore(ForgeEbComposition.COUNT_PROPERTY, c);
      restore(ForgeEbComposition.SELECTION_PROPERTY, s);
    }
  }

  private static void restore(String k, String v) {
    if (v == null) {
      System.clearProperty(k);
    } else {
      System.setProperty(k, v);
    }
  }

  // ── draws ────────────────────────────────────────────────────────────────────────────────────

  @Test
  void targetsStayInRangeAreLogUniformAndOncePerSlot() {
    ForgeEbComposition c = ForgeEbComposition.parse("64-8500", null, "42");
    int n = 4000;
    int belowGeoMean = 0;
    long lo = Long.MAX_VALUE;
    long hi = 0;
    for (long slot = 0; slot < n; slot++) {
      long t = c.drawFor(slot, 13_888).targetTxs();
      assertTrue(t >= 64 && t <= 8500, "draw " + t);
      assertEquals(t, c.drawFor(slot, 13_888).targetTxs(), "same slot, same draw");
      lo = Math.min(lo, t);
      hi = Math.max(hi, t);
      if (t < Math.sqrt(64.0 * 8500.0)) {
        belowGeoMean++;
      }
    }
    assertEquals(n, c.countDraws(), "one draw per slot, not per call");
    // Log-uniform: half the mass is below the geometric mean (~737); a uniform draw has ~8%.
    double frac = belowGeoMean / (double) n;
    assertTrue(frac > 0.45 && frac < 0.55, "fraction below the geometric mean " + frac);
    assertTrue(lo < 100 && hi > 5000, "spread " + lo + ".." + hi);
  }

  @Test
  void theTargetNeverExceedsTheHardEbLimit() {
    ForgeEbComposition c = ForgeEbComposition.parse("64-100000", null, "3");
    for (long slot = 0; slot < 500; slot++) {
      assertTrue(c.drawFor(slot, 13_888).targetTxs() <= 13_888);
    }
    ForgeEbComposition d = ForgeEbComposition.parse("20000-30000", null, "3");
    assertEquals(13_888, d.drawFor(1, 13_888).targetTxs(), "a range wholly above clamps to it");
  }

  @Test
  void aSeedReproducesAndPoliciesAreRoughlyUniform() {
    ForgeEbComposition a = ForgeEbComposition.parse("64-8500", "mixed", "9");
    ForgeEbComposition b = ForgeEbComposition.parse("64-8500", "mixed", "9");
    for (long slot = 0; slot < 3000; slot++) {
      assertEquals(a.drawFor(slot, 13_888), b.drawFor(slot, 13_888));
    }
    for (Policy p : new Policy[] {Policy.FIFO, Policy.LARGEST_FIRST, Policy.SMALLEST_FIRST}) {
      long k = a.policyDraws(p);
      assertTrue(k > 850 && k < 1150, p + " " + k);
    }
    assertEquals(0L, a.policyDraws(Policy.JOINT), "mixed never draws the joint walk");
    ForgeEbComposition fifoOnly = ForgeEbComposition.parse("64-8500", "fifo", "9");
    assertEquals(Policy.FIFO, fifoOnly.drawFor(1, 13_888).policy());
    ForgeEbComposition mixedOnly = ForgeEbComposition.parse(null, "mixed", "9");
    assertEquals(0L, mixedOnly.drawFor(1, 13_888).targetTxs(), "no count range: no target");
  }

  // ── selection ────────────────────────────────────────────────────────────────────────────────

  private static List<Item> flat() {
    return List.of(
        new Item("a", 300),
        new Item("b", 100),
        new Item("c", 500),
        new Item("d", 100),
        new Item("e", 200));
  }

  @Test
  void fifoIsTheForgesOwnPrefix() {
    Selection<Item> s = select(flat(), Policy.FIFO, 3, 0, 0);
    assertEquals(List.of("a", "b", "c"), ids(s));
    assertEquals(Bound.TXS, s.bound());
    s = select(flat(), Policy.FIFO, 0, 450, 0);
    assertEquals(List.of("a", "b"), ids(s), "the prefix stops at the first that does not fit");
    assertEquals(Bound.BYTES, s.bound());
    s = select(flat(), Policy.FIFO, 0, 0, 0);
    assertEquals(5, s.items().size());
    assertEquals(Bound.MEMPOOL, s.bound());
    assertTrue(s.items() == flat() || s.items().equals(flat()));
  }

  @Test
  void fifoMatchesForgeEbCapPrefixOnRandomLimits() {
    // The legacy prefix cut over the same data must agree item for item.
    List<Item> items = new ArrayList<>();
    for (int i = 0; i < 40; i++) {
      items.add(new Item("t" + i, 50 + (i * 37L) % 400));
    }
    for (long bytes : new long[] {0, 1000, 5000, 9000}) {
      for (long txs : new long[] {0, 1, 7, 39}) {
        Selection<Item> s = select(items, Policy.FIFO, txs, bytes, 0);
        long total = 0;
        int keep = 0;
        for (Item i : items) {
          if ((txs > 0 && keep >= txs) || (bytes > 0 && total + i.size() > bytes)) {
            break;
          }
          total += i.size();
          keep++;
        }
        assertEquals(items.subList(0, keep), s.items(), "bytes=" + bytes + " txs=" + txs);
      }
    }
  }

  @Test
  void largestAndSmallestFirstOrderBySize() {
    assertEquals(
        List.of("c", "a", "e", "b", "d"), ids(select(flat(), Policy.LARGEST_FIRST, 0, 0, 0)));
    assertEquals(
        List.of("b", "d", "e", "a", "c"), ids(select(flat(), Policy.SMALLEST_FIRST, 0, 0, 0)));
    assertEquals(
        List.of("c", "a"), ids(select(flat(), Policy.LARGEST_FIRST, 2, 0, 0)), "fills to the count");
    Selection<Item> small = select(flat(), Policy.SMALLEST_FIRST, 3, 0, 0);
    assertEquals(List.of("b", "d", "e"), ids(small));
    assertEquals(Bound.TXS, small.bound());
  }

  @Test
  void aSizePolicyKeepsFillingAfterOneThatDoesNotFit() {
    // 700 bytes: largest-first takes c(500), skips a(300)? 500+300>700 -> skip; e(200) fits.
    Selection<Item> s = select(flat(), Policy.LARGEST_FIRST, 0, 700, 0);
    assertEquals(List.of("c", "e"), ids(s));
    assertEquals(700L, s.bytes());
    assertEquals(Bound.BYTES, s.bound());
  }

  @Test
  void aChildFollowsItsParentEvenWhenLarger() {
    // child is the biggest, but it can only come after p; q is independent.
    List<Item> items =
        List.of(
            new Item("p", 100), new Item("child", 900, List.of("p")), new Item("q", 400));
    List<String> largest = ids(select(items, Policy.LARGEST_FIRST, 0, 0, 0));
    assertEquals(List.of("q", "p", "child"), largest, "q is ready first; child only after p");
    List<String> smallest = ids(select(items, Policy.SMALLEST_FIRST, 0, 0, 0));
    assertEquals(List.of("p", "q", "child"), smallest);
  }

  @Test
  void aChildWhoseParentWasNotTakenIsSkipped() {
    List<Item> items =
        List.of(
            new Item("p", 600), new Item("child", 50, List.of("p")), new Item("q", 100));
    // 300 bytes: p does not fit, so its child is never ready; q is taken.
    for (Policy p : new Policy[] {Policy.LARGEST_FIRST, Policy.SMALLEST_FIRST, Policy.FIFO}) {
      Selection<Item> s = select(items, p, 0, 300, 0);
      assertTrue(!ids(s).contains("child"), p + " " + ids(s));
      assertTrue(!ids(s).contains("p"), p + " " + ids(s));
    }
    // Same through a count cut: child alone is never selected without p.
    assertEquals(List.of("q"), ids(select(items, Policy.SMALLEST_FIRST, 1, 0, 0)).subList(0, 1));
  }

  @Test
  void parentsOutsideTheListImposeNoOrder() {
    List<Item> items =
        List.of(new Item("x", 300, List.of("on-chain")), new Item("y", 100, List.of("on-chain")));
    assertEquals(List.of("y", "x"), ids(select(items, Policy.SMALLEST_FIRST, 0, 0, 0)));
  }

  @Test
  void everyPolicyKeepsEveryDependencyBeforeItsChildOnADeepRandomDag() {
    java.util.Random r = new java.util.Random(5);
    List<Item> items = new ArrayList<>();
    for (int i = 0; i < 300; i++) {
      List<String> deps = new ArrayList<>();
      if (i > 0 && r.nextInt(3) > 0) {
        deps.add("t" + r.nextInt(i));
      }
      if (i > 1 && r.nextInt(4) == 0) {
        deps.add("t" + r.nextInt(i));
      }
      items.add(new Item("t" + i, 40 + r.nextInt(900), deps));
    }
    for (Policy p : Policy.values()) {
      for (long bytes : new long[] {0, 20_000, 60_000}) {
        for (long txs : new long[] {0, 17, 120}) {
          List<Item> chosen = select(items, p, txs, bytes, 0).items();
          Set<String> seen = new HashSet<>();
          long total = 0;
          for (Item i : chosen) {
            for (String d : i.deps()) {
              assertTrue(seen.contains(d), p + ": " + i.id() + " before its parent " + d);
            }
            assertTrue(seen.add(i.id()), "no duplicates");
            total += i.size();
          }
          if (bytes > 0) {
            assertTrue(total <= bytes, p + " bytes " + total + " > " + bytes);
          }
          if (txs > 0) {
            assertTrue(chosen.size() <= txs);
          }
        }
      }
    }
  }

  @Test
  void passStateTxsKeepTheirMempoolOrderUnderBothSizePolicies() {
    // proposal -> vote: the vote refers to the proposal by GovActionId, not by an input.
    List<Item> items =
        List.of(
            new Item("proposal", 100, List.of(), true),
            new Item("vote", 900, List.of(), true),
            new Item("free", 500));
    assertEquals(
        List.of("free", "proposal", "vote"), ids(select(items, Policy.LARGEST_FIRST, 0, 0, 0)));
    assertEquals(
        List.of("proposal", "free", "vote"), ids(select(items, Policy.SMALLEST_FIRST, 0, 0, 0)));
  }

  @Test
  void skippingAPassStateTxDropsEveryLaterOne() {
    List<Item> items =
        List.of(
            new Item("a", 800, List.of(), true),
            new Item("b", 50, List.of(), true),
            new Item("c", 60, List.of(), true),
            new Item("plain", 70));
    for (Policy p : new Policy[] {Policy.LARGEST_FIRST, Policy.SMALLEST_FIRST}) {
      Selection<Item> s = select(items, p, 0, 500, 0);
      assertEquals(List.of("plain"), ids(s), p.toString());
    }
  }

  @Test
  void theFillStopsOnceNothingCanFit() {
    List<Item> items = new ArrayList<>();
    for (int i = 0; i < 1000; i++) {
      items.add(new Item("t" + i, 100));
    }
    Selection<Item> s = select(items, Policy.SMALLEST_FIRST, 0, 250, 0);
    assertEquals(2, s.items().size());
    assertEquals(Bound.BYTES, s.bound());
    s = select(items, Policy.LARGEST_FIRST, 0, 0, 36 * 3 + 20);
    assertEquals(3, s.items().size());
    assertEquals(Bound.REFS, s.bound());
  }

  @Test
  void theDrawCeilingFollowsTheReferencesCapacity() {
    assertEquals(13_888L, ForgeEbComposition.maxTxsFor(13_888, 0));
    assertEquals(2_857L, ForgeEbComposition.maxTxsFor(13_888, 100_000));
    assertEquals(13_888L, ForgeEbComposition.maxTxsFor(13_888, 600_000));
    assertEquals(1L, ForgeEbComposition.maxTxsFor(13_888, 10));
  }

  @Test
  void boundIsCountedOncePerSlot() {
    ForgeEbComposition c = ForgeEbComposition.parse("64-8500", null, "1");
    c.noteApplied(1, new ForgeEbComposition.Applied(100, 90, 9000, Bound.BYTES));
    c.noteApplied(1, new ForgeEbComposition.Applied(100, 90, 9000, Bound.BYTES));
    assertEquals(1L, c.boundCount(Bound.BYTES));
  }

  @Test
  void aReaderPrecedesALaterSpenderOfTheSameInputAndSkippingItDropsTheSpender() {
    Item reader = new Item("reader", 100, List.of(), false, List.of(), List.of("O#0"));
    Item spender = new Item("spender", 900, List.of(), false, List.of("O#0"), List.of());
    Item other = new Item("other", 300);
    for (Policy p : new Policy[] {Policy.LARGEST_FIRST, Policy.SMALLEST_FIRST}) {
      List<String> order = ids(select(List.of(reader, spender, other), p, 0, 0, 0));
      assertTrue(order.indexOf("reader") < order.indexOf("spender"), p + " " + order);
      // The reader does not fit: the spender goes with it.
      Item bigReader = new Item("reader", 800, List.of(), false, List.of(), List.of("O#0"));
      assertEquals(
          List.of("other"), ids(select(List.of(bigReader, spender, other), p, 0, 500, 0)), "" + p);
    }
  }

  @Test
  void theReferencesCapacityBinds() {
    // 50-byte txs cost 34 + 2 = 36 reference bytes each; room for 4.
    List<Item> items = new ArrayList<>();
    for (int i = 0; i < 10; i++) {
      items.add(new Item("t" + i, 50));
    }
    long refCost = EbForge.referenceBytes(50);
    assertEquals(36L, refCost);
    for (Policy p : Policy.values()) {
      Selection<Item> s = select(items, p, 0, 0, 4 * refCost + 3);
      assertEquals(4, s.items().size(), p.toString());
      assertEquals(Bound.REFS, s.bound(), p.toString());
    }
    // The count binds first when it is lower than the references allow.
    assertEquals(Bound.TXS, select(items, Policy.SMALLEST_FIRST, 2, 0, 4 * refCost).bound());
  }

  @Test
  void combinedLimitsTakeTheTightestAndNameIt() {
    List<Item> items = new ArrayList<>();
    for (int i = 0; i < 100; i++) {
      items.add(new Item("t" + i, 100));
    }
    Selection<Item> s = select(items, Policy.FIFO, 50, 3000, 0);
    assertEquals(30, s.items().size());
    assertEquals(Bound.BYTES, s.bound());
    s = select(items, Policy.FIFO, 20, 3000, 0);
    assertEquals(20, s.items().size());
    assertEquals(Bound.TXS, s.bound());
    s = select(items, Policy.LARGEST_FIRST, 20, 3000, 36 * 10);
    assertEquals(10, s.items().size());
    assertEquals(Bound.REFS, s.bound());
    s = select(items, Policy.SMALLEST_FIRST, 500, 0, 0);
    assertEquals(100, s.items().size());
    assertEquals(Bound.MEMPOOL, s.bound());
  }

  @Test
  void theLogFieldsCarryTargetPolicyMeanAndBound() {
    assertEquals(
        " targetTxs=737 policy=largest-first meanTx=250 bound=refs",
        ForgeEbComposition.logFields(737, "largest-first", 4, 1000, "refs"));
    assertEquals(
        " targetTxs=0 policy=fifo meanTx=0 bound=mempool",
        ForgeEbComposition.logFields(0, "fifo", 0, 0, "mempool"));
  }

  @Test
  void metricsCountDrawsPoliciesAndBounds() {
    ForgeEbComposition c = ForgeEbComposition.parse("64-8500", "mixed", "1");
    c.drawFor(1, 13_888);
    c.noteApplied(1, new ForgeEbComposition.Applied(100, 90, 9000, Bound.BYTES));
    String text = c.prometheus();
    assertTrue(text.contains("bean_forge_eb_target_draws_total 1"), text);
    assertTrue(text.contains("bean_forge_eb_bound_total{bound=\"bytes\"} 1"), text);
    assertEquals(100L, c.appliedTxsAt(1));
    assertEquals(0L, c.appliedTxsAt(2), "unknown slot: none");
  }
}
