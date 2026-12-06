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

import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * #77: {@link FollowRejectTracker} — the bounded, thread-safe evidence store behind the follow-path
 * fail-open. Verifies distinct-peer accumulation, per-(peer,hash) idempotency (so a reconnect-poll
 * re-offer does not double-count or re-alert), and the LRU bound.
 */
final class FollowRejectTrackerTest {

  @Test
  void accumulatesDistinctPeersPerHash() {
    FollowRejectTracker t = new FollowRejectTracker(1024);
    FollowRejectTracker.Snapshot s1 = t.record("hashA", "p1");
    assertTrue(s1.added(), "first sighting of p1 for hashA is new");
    assertEquals(Set.of("p1"), s1.rejectors());

    FollowRejectTracker.Snapshot s2 = t.record("hashA", "p2");
    assertTrue(s2.added());
    assertEquals(Set.of("p1", "p2"), s2.rejectors());
  }

  @Test
  void repeatPeerHashIsIdempotentAndNotNewlyAdded() {
    FollowRejectTracker t = new FollowRejectTracker(1024);
    t.record("hashA", "p1");
    FollowRejectTracker.Snapshot again = t.record("hashA", "p1");
    assertFalse(again.added(), "re-recording (p1, hashA) does not re-add — no double alert");
    assertEquals(Set.of("p1"), again.rejectors(), "the set is unchanged");
  }

  @Test
  void hashesAreTrackedIndependently() {
    FollowRejectTracker t = new FollowRejectTracker(1024);
    t.record("hashA", "p1");
    FollowRejectTracker.Snapshot b = t.record("hashB", "p1");
    assertEquals(Set.of("p1"), b.rejectors(), "hashB has its own rejector set");
    assertEquals(2, t.trackedHashes());
  }

  @Test
  void snapshotIsAnImmutableCopy() {
    FollowRejectTracker t = new FollowRejectTracker(1024);
    Set<String> rejectors = t.record("hashA", "p1").rejectors();
    org.junit.jupiter.api.Assertions.assertThrows(
        UnsupportedOperationException.class, () -> rejectors.add("x"));
  }

  @Test
  void evictsOldestHashesPastTheBound() {
    FollowRejectTracker t = new FollowRejectTracker(2);
    t.record("h1", "p");
    t.record("h2", "p");
    t.record("h3", "p"); // exceeds the bound of 2 → oldest (h1) evicted
    assertEquals(2, t.trackedHashes(), "the LRU bound holds");
    // h1 was evicted, so recording it again looks fresh (added == true).
    assertTrue(t.record("h1", "p").added(), "the evicted hash is re-tracked from scratch");
  }

  /** AD10 (+): below the bound, a re-recorded hot hash keeps its distinct-rejector set. */
  @Test
  void ad10_hotHashSurvivesWhenRecentlyReRecorded() {
    FollowRejectTracker t = new FollowRejectTracker(3);
    t.record("hot", "p1");
    t.record("a", "p");
    t.record("hot", "p2"); // refreshes recency
    t.record("b", "p");
    t.record("c", "p"); // evicts the least-recently recorded, which is "a", not "hot"
    FollowRejectTracker.Snapshot s = t.record("hot", "p2");
    assertFalse(s.added(), "AD10: hot's evidence survived the flood");
    assertEquals(Set.of("p1", "p2"), s.rejectors());
  }

  /** AD10 (-/regression): 4096 distinct junk hashes cannot evict a hot hash that keeps recurring. */
  @Test
  void ad10_floodOf4096DistinctHashesDoesNotEvictHotHash() {
    FollowRejectTracker t = new FollowRejectTracker(4096);
    t.record("hot", "p1");
    t.record("hot", "p2");
    for (int i = 0; i < 4096; i++) {
      t.record("junk" + i, "adv");
      if (i % 1000 == 999) {
        t.record("hot", "p1"); // the canonical header keeps being re-offered
      }
    }
    FollowRejectTracker.Snapshot s = t.record("hot", "p1");
    assertEquals(Set.of("p1", "p2"), s.rejectors(), "AD10: distinct-rejector evidence retained");
    assertEquals(4096, t.trackedHashes());
  }
}
