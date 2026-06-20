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
package com.zw3rk.bean.node.p2p;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;
import org.junit.jupiter.api.Test;

/** {@link StickyPeers}: keep most of the follow set across reconciles, churn a bounded fraction. */
final class StickyPeersTest {

  private static final long HOT = 60_000; // hot-window for the delivery-ranked tests

  /** A base sampler that yields a fresh batch of {@code n} distinct peers on each call. */
  private static Supplier<List<String>> freshBatches(int n) {
    AtomicInteger gen = new AtomicInteger();
    return () -> {
      int g = gen.incrementAndGet();
      return java.util.stream.IntStream.range(0, n).mapToObj(i -> "g" + g + "_" + i).toList();
    };
  }

  /** A base sampler that returns {@code first} on the first call, then {@code rest} forever. */
  private static Supplier<List<String>> twoBatches(List<String> first, List<String> rest) {
    AtomicInteger n = new AtomicInteger();
    return () -> n.getAndIncrement() == 0 ? first : rest;
  }

  /** A delivery-recency lookup backed by a mutable map ({@code Long.MIN_VALUE} when absent). */
  private static ToLongFunction<String> served(Map<String, Long> m) {
    return p -> m.getOrDefault(p, Long.MIN_VALUE);
  }

  private static long overlap(List<String> a, List<String> b) {
    Set<String> s = new HashSet<>(a);
    return b.stream().filter(s::contains).count();
  }

  @Test
  void firstCallSeedsFromFreshSample() {
    Supplier<List<String>> sticky = StickyPeers.wrap(freshBatches(4), 4, 0.5);
    assertEquals(List.of("g1_0", "g1_1", "g1_2", "g1_3"), sticky.get());
  }

  @Test
  void halfChurnKeepsHalfAcrossCyclesAndStaysAtTarget() {
    Supplier<List<String>> sticky = StickyPeers.wrap(freshBatches(4), 4, 0.5);
    List<String> c1 = sticky.get();
    List<String> c2 = sticky.get();
    assertEquals(4, c2.size(), "size held at target");
    assertEquals(2, overlap(c1, c2), "half of the previous set is retained (churnFraction=0.5)");
  }

  @Test
  void fullReRollIsTheOldBehaviour() {
    Supplier<List<String>> sticky = StickyPeers.wrap(freshBatches(4), 4, 1.0);
    List<String> c1 = sticky.get();
    List<String> c2 = sticky.get();
    assertEquals(0, overlap(c1, c2), "churnFraction=1 ⇒ nothing retained, a full re-roll");
  }

  @Test
  void fullyStickyHoldsTheSetForever() {
    Supplier<List<String>> sticky = StickyPeers.wrap(freshBatches(4), 4, 0.0);
    List<String> c1 = sticky.get();
    List<String> c2 = sticky.get();
    List<String> c3 = sticky.get();
    assertEquals(c1, c2, "churnFraction=0 ⇒ the set is fully retained");
    assertEquals(c1, c3);
  }

  @Test
  void aPeerRotatesOutAfterAboutOneOverChurnFractionCycles() {
    // churnFraction=0.5, target=4 ⇒ a peer should linger ~2 cycles, not forever.
    Supplier<List<String>> sticky = StickyPeers.wrap(freshBatches(4), 4, 0.5);
    sticky.get(); // c1: g1_*
    List<String> c2 = sticky.get(); // introduces g2_* (some retained from g1)
    String tracked = c2.stream().filter(p -> p.startsWith("g2_")).findFirst().orElseThrow();
    int seenCycles = 1;
    for (int i = 0; i < 6; i++) {
      if (sticky.get().contains(tracked)) {
        seenCycles++;
      } else {
        break;
      }
    }
    assertTrue(
        seenCycles <= 3, "a peer does not linger indefinitely (rotated out), was " + seenCycles);
  }

  // ---- #76: stickiness by delivery speed -------------------------------------------------------

  @Test
  void aRecentlyServedPeerSurvivesEvenWhenItIsTheOldest() {
    // previous = [A,B,C,D] (A oldest). keep=2 (churn 0.5): pure FIFO would drop A,B and keep C,D.
    // A just delivered the tip ⇒ it must be floated into the kept tail despite being the oldest.
    Map<String, Long> s = new java.util.HashMap<>();
    Supplier<List<String>> base =
        twoBatches(List.of("A", "B", "C", "D"), List.of("E", "F", "G", "H"));
    Supplier<List<String>> sticky = StickyPeers.wrap(base, 4, 0.5, served(s), HOT);
    assertEquals(List.of("A", "B", "C", "D"), sticky.get(), "seed");
    s.put("A", System.currentTimeMillis()); // A served the tip just now ⇒ hot
    List<String> c2 = sticky.get();
    assertTrue(c2.contains("A"), "the hot peer survives though it was the oldest");
    assertFalse(c2.contains("B"), "a cold old peer is churned in its place");
    assertEquals(4, c2.size(), "still at target");
  }

  @Test
  void aSilentPeerIsChurnedBeforeARecentlyServedOne() {
    Map<String, Long> s = new java.util.HashMap<>();
    Supplier<List<String>> base =
        twoBatches(List.of("A", "B", "C", "D"), List.of("E", "F", "G", "H"));
    Supplier<List<String>> sticky = StickyPeers.wrap(base, 4, 0.5, served(s), HOT);
    sticky.get();
    s.put("A", System.currentTimeMillis()); // hot
    s.put("B", System.currentTimeMillis() - 5 * HOT); // served long ago ⇒ cold (silent/stalled)
    List<String> c2 = sticky.get();
    assertTrue(c2.contains("A"), "recently-served kept");
    assertFalse(c2.contains("B"), "a long-silent peer is churned even though it has a stale stamp");
  }

  @Test
  void noDeliveryInfoFallsBackToFifo() {
    // servedAt always MIN_VALUE ⇒ behaves exactly like the 3-arg FIFO wrap (new peers' grace).
    Map<String, Long> s = new java.util.HashMap<>();
    Supplier<List<String>> sticky = StickyPeers.wrap(freshBatches(4), 4, 0.5, served(s), HOT);
    List<String> c1 = sticky.get();
    List<String> c2 = sticky.get();
    assertEquals(2, overlap(c1, c2), "no delivery info ⇒ FIFO half-churn, unchanged");
  }

  @Test
  void churnZeroIsFullyStickyEvenWithDelivery() {
    Map<String, Long> s = new java.util.HashMap<>();
    Supplier<List<String>> sticky = StickyPeers.wrap(freshBatches(4), 4, 0.0, served(s), HOT);
    List<String> c1 = sticky.get();
    assertEquals(c1, sticky.get(), "churn 0 ⇒ fully sticky regardless of delivery");
  }

  @Test
  void highStickinessGivesHighOverlapStability() {
    // churnFraction=0.25 ⇒ ~75% of the set persists each cycle (the production default).
    Supplier<List<String>> sticky = StickyPeers.wrap(freshBatches(20), 20, 0.25);
    List<String> prev = sticky.get();
    for (int i = 0; i < 5; i++) {
      List<String> next = sticky.get();
      assertEquals(20, next.size());
      assertTrue(overlap(prev, next) >= 14, "≥70% retained each cycle; was " + overlap(prev, next));
      prev = next;
    }
  }
}
