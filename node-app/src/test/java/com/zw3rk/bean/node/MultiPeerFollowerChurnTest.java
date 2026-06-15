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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.MultiPeerFollower.Delta;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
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
}
