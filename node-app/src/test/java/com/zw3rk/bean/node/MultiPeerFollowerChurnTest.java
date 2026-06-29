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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.MultiPeerFollower.Delta;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * The pure churn decision behind the dynamic {@link
 * MultiPeerFollower#follow(java.util.function.Supplier, java.util.function.BooleanSupplier, long)}
 * — given the currently-followed (active) peers and the governor's freshly-desired set, which to
 * start and which to stop. The threaded reconcile loop itself is exercised by the owner-gated live
 * soak (it spins real connect→follow virtual threads), like the rest of the live mux path; this
 * nails down the decision deterministically.
 */
final class MultiPeerFollowerChurnTest {

  private static Set<String> set(String... peers) {
    // Insertion-ordered so the asserted start/stop ordering is deterministic.
    return new LinkedHashSet<>(List.of(peers));
  }

  @Test
  void emptyActiveStartsEveryDesiredPeerInOrder() {
    Delta d = MultiPeerFollower.delta(set(), set("a:1", "b:2", "c:3"));
    assertEquals(List.of("a:1", "b:2", "c:3"), List.copyOf(d.toStart()), "all desired are started");
    assertTrue(d.toStop().isEmpty(), "nothing to stop from an empty active set");
  }

  @Test
  void emptyDesiredStopsEveryActivePeer() {
    Delta d = MultiPeerFollower.delta(set("a:1", "b:2"), set());
    assertTrue(d.toStart().isEmpty(), "nothing to start when nothing is desired");
    assertEquals(List.of("a:1", "b:2"), List.copyOf(d.toStop()), "every active peer is retired");
  }

  @Test
  void overlapStartsOnlyTheNewAndStopsOnlyTheDeparted() {
    // active {a,b,c} → desired {b,c,d}: 'a' departs, 'd' arrives, 'b'/'c' are kept (neither set).
    Delta d = MultiPeerFollower.delta(set("a:1", "b:2", "c:3"), set("b:2", "c:3", "d:4"));
    assertEquals(List.of("d:4"), List.copyOf(d.toStart()), "only the newly-selected peer starts");
    assertEquals(List.of("a:1"), List.copyOf(d.toStop()), "only the dropped peer stops");
  }

  @Test
  void identicalSetsProduceNoChurn() {
    Delta d = MultiPeerFollower.delta(set("a:1", "b:2"), set("a:1", "b:2"));
    assertTrue(d.toStart().isEmpty(), "no new peers");
    assertTrue(d.toStop().isEmpty(), "no departed peers");
  }

  @Test
  void disjointSetsStartAllDesiredAndStopAllActive() {
    Delta d = MultiPeerFollower.delta(set("a:1", "b:2"), set("c:3", "d:4"));
    assertEquals(List.of("c:3", "d:4"), List.copyOf(d.toStart()), "the whole new set starts");
    assertEquals(List.of("a:1", "b:2"), List.copyOf(d.toStop()), "the whole old set stops");
  }

  // --- #64 warm/hot split: the pure hot-set selection (Stage 2) ---

  private static final Function<String, OptionalDouble> NO_RTT = p -> OptionalDouble.empty();

  private static Map<String, Long> tips(Object... kv) {
    Map<String, Long> m = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) {
      m.put((String) kv[i], ((Number) kv[i + 1]).longValue());
    }
    return m;
  }

  @Test
  void hotSelectionCapsAtHotTargetAndKeepsTheFreshest() {
    // 6 connected, hotTarget 3, no pins. The freshest two (by candidate-tip blockNo) plus... wait —
    // exactly hotTarget=3 hot: the 3 freshest are kept, the staler/tip-less ones stay warm.
    Set<String> connected = set("fresh:1", "mid:2", "stale:3", "none1:4", "none2:5", "low:6");
    Map<String, Long> tips = tips("fresh:1", 100, "mid:2", 90, "stale:3", 80, "low:6", 70);
    Set<String> hot =
        MultiPeerFollower.hotSelection(connected, Set.of(), Set.of(), tips, NO_RTT, 3);
    assertEquals(set("fresh:1", "mid:2", "stale:3"), hot, "only the 3 freshest are hot");
    assertEquals(3, hot.size(), "the hot set is capped at hotTarget");
  }

  @Test
  void hotSelectionAlwaysPinsRootsAndBigLedgerEvenWhenRankedWorst() {
    // big:9 has NO candidate tip (would rank last), yet it is pinned (a big-ledger backbone peer),
    // so it is ALWAYS hot — displacing a fresher non-pinned peer from the capped set. This is the
    // "a forged block must reach the fast core" guarantee: the backbone is never starved.
    Set<String> connected = set("big:9", "fresh:1", "mid:2");
    Map<String, Long> tips = tips("fresh:1", 100, "mid:2", 90);
    Set<String> hot =
        MultiPeerFollower.hotSelection(
            connected, Set.of(), set("big:9"), tips, NO_RTT, 2); // hotTarget 2
    assertTrue(hot.contains("big:9"), "the pinned backbone peer is hot despite ranking worst");
    assertTrue(hot.contains("fresh:1"), "the freshest non-pinned peer fills the remaining slot");
    assertFalse(hot.contains("mid:2"), "the staler non-pinned peer is squeezed out by the pin");
    assertEquals(2, hot.size(), "pinned + the best fill, capped at hotTarget");
  }

  @Test
  void hotSelectionKeepsAllPinnedEvenWhenPinnedExceedsHotTarget() {
    // 3 pinned roots, hotTarget 2: every pinned peer is still hot (the pin overrides the ceiling —
    // roots/backbone are never demoted), so the hot set is the 3 pins.
    Set<String> connected = set("r1:1", "r2:2", "r3:3", "x:4");
    Set<String> hot =
        MultiPeerFollower.hotSelection(
            connected, Set.of(), set("r1:1", "r2:2", "r3:3"), tips(), NO_RTT, 2);
    assertEquals(
        set("r1:1", "r2:2", "r3:3"), hot, "all pinned stay hot, the ceiling notwithstanding");
    assertFalse(hot.contains("x:4"), "no slot left for the non-pinned peer");
  }

  @Test
  void hotSelectionBreaksTipTiesByLowerRtt() {
    // equal candidate tips → the lower-RTT peer wins the single hot slot.
    Set<String> connected = set("slow:1", "fast:2");
    Map<String, Long> tips = tips("slow:1", 100, "fast:2", 100);
    Function<String, OptionalDouble> rtt =
        p ->
            switch (p) {
              case "slow:1" -> OptionalDouble.of(20_000_000.0); // 20ms
              case "fast:2" -> OptionalDouble.of(10_000_000.0); // 10ms
              default -> OptionalDouble.empty();
            };
    Set<String> hot = MultiPeerFollower.hotSelection(connected, Set.of(), Set.of(), tips, rtt, 1);
    assertEquals(set("fast:2"), hot, "among equally-fresh peers the faster (lower-RTT) one is hot");
  }

  @Test
  void hotSelectionIsDeterministic() {
    Set<String> connected = set("a:1", "b:2", "c:3", "d:4", "e:5");
    Map<String, Long> tips = tips("a:1", 50, "b:2", 50, "c:3", 50); // ties → stable string order
    Set<String> first =
        MultiPeerFollower.hotSelection(connected, Set.of(), Set.of(), tips, NO_RTT, 3);
    Set<String> second =
        MultiPeerFollower.hotSelection(connected, Set.of(), Set.of(), tips, NO_RTT, 3);
    assertEquals(List.copyOf(first), List.copyOf(second), "same inputs ⇒ same hot set + order");
  }
}
