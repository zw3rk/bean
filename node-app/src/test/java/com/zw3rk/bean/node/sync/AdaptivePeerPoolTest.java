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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The turbo adaptive peer pool (turbo-p2p #5): the mutable candidate set the fetch pool draws from,
 * curated periodically — drop the slow tail + stalled peers, add (audition) newcomers from
 * PeerSharing — to converge the pool on the fastest servers. Curation removes peers from
 * <em>candidacy</em> only (it never force-closes a live connection) and honours a {@code minKeep}
 * floor, so it curates gradually and cannot starve the workers (the failure mode the earlier
 * per-fetch eviction hit).
 */
final class AdaptivePeerPoolTest {

  private static void recordMBs(PeerScoreboard<String> sb, String peer, long mbPerSec) {
    sb.recordFetch(peer, mbPerSec * 1_000_000L, 1_000_000_000L);
  }

  @Test
  void newcomersAreAddedAndDeduplicated() {
    AdaptivePeerPool<String> pool = new AdaptivePeerPool<>(List.of("a", "b"));
    assertEquals(2, pool.add(List.of("c", "d")), "two genuinely new peers added");
    assertEquals(0, pool.add(List.of("a", "c")), "already-present peers are not re-added");
    assertEquals(4, pool.size());
    assertTrue(pool.candidates().containsAll(List.of("a", "b", "c", "d")));
  }

  @Test
  void curateDropsTheSlowScoredTail() {
    AdaptivePeerPool<String> pool = new AdaptivePeerPool<>(List.of("fast", "mid", "slow"));
    PeerScoreboard<String> sb = new PeerScoreboard<>(0.5);
    recordMBs(sb, "fast", 100);
    recordMBs(sb, "mid", 50);
    recordMBs(sb, "slow", 5);
    // below 30% of the best (100) ⇒ only "slow".
    List<String> dropped = pool.curate(sb, 0.30, 1, 99, 1);
    assertEquals(List.of("slow"), dropped);
    assertEquals(List.of("fast", "mid"), pool.candidates().stream().sorted().toList());
  }

  @Test
  void curateKeepsUnauditionedNewcomers() {
    AdaptivePeerPool<String> pool = new AdaptivePeerPool<>(List.of("fast", "newcomer"));
    PeerScoreboard<String> sb = new PeerScoreboard<>(0.5);
    recordMBs(sb, "fast", 100);
    // "newcomer" has no stats — it must survive curation (it deserves an audition first).
    assertTrue(pool.curate(sb, 0.30, 1, 99, 1).isEmpty());
    assertEquals(2, pool.size());
  }

  @Test
  void curateRespectsTheMinKeepFloor() {
    AdaptivePeerPool<String> pool = new AdaptivePeerPool<>(List.of("a", "b", "c"));
    PeerScoreboard<String> sb = new PeerScoreboard<>(0.5);
    recordMBs(sb, "a", 10);
    recordMBs(sb, "b", 8);
    recordMBs(sb, "c", 5);
    // All three are below 0.9×best, but minKeep=2 ⇒ only the single worst is dropped.
    List<String> dropped = pool.curate(sb, 0.90, 1, 99, 2);
    assertEquals(List.of("c"), dropped, "worst-first, floored at minKeep");
    assertEquals(2, pool.size());
  }

  @Test
  void addRejectsAnUnscoredFloodBeyondTheCandidacyCap() {
    // P-MED-02: PeerSharing replies (255 addresses each) refill the pool and curate() only drops
    // peers AFTER they accumulate minSamples scores, so an adversarial peer could grow candidacy
    // without bound. add() must cap the pool, rejecting newcomers once full — never evicting the
    // peers already there (scored or mid-audition).
    AdaptivePeerPool<String> pool = new AdaptivePeerPool<>(List.of("scored-a", "scored-b"));
    PeerScoreboard<String> sb = new PeerScoreboard<>(0.5);
    recordMBs(sb, "scored-a", 100);
    recordMBs(sb, "scored-b", 50);

    List<String> flood = new java.util.ArrayList<>();
    for (int i = 0; i < 10_000; i++) {
      flood.add("adversarial-" + i);
    }
    int added = pool.add(flood);
    assertTrue(
        pool.size() <= AdaptivePeerPool.MAX_CANDIDATES,
        "a 10k unscored flood must not grow the pool past the cap (size " + pool.size() + ")");
    assertEquals(
        AdaptivePeerPool.MAX_CANDIDATES - 2, added, "only up to the cap is genuinely added");
    assertTrue(
        pool.candidates().containsAll(List.of("scored-a", "scored-b")),
        "already-scored peers are retained — the cap rejects newcomers, it never evicts");
    assertEquals(0, pool.add(List.of("late-1", "late-2")), "a full pool rejects all newcomers");

    // Curation stays the only path that frees slots: after it drops the slow scored tail, a
    // newcomer is accepted again.
    recordMBs(sb, "adversarial-0", 1); // score one flood peer far below scored-a's 100
    pool.curate(sb, 0.30, 1, 99, 1);
    assertFalse(pool.candidates().contains("adversarial-0"), "the slow scored peer was dropped");
    assertEquals(1, pool.add(List.of("late-1")), "curation freed a slot for a newcomer");
  }

  @Test
  void curateDropsStalledHighFailurePeersEvenWithoutSamples() {
    AdaptivePeerPool<String> pool = new AdaptivePeerPool<>(List.of("good", "stalled"));
    PeerScoreboard<String> sb = new PeerScoreboard<>(0.5);
    recordMBs(sb, "good", 100);
    for (int i = 0; i < 5; i++) {
      sb.recordFailure("stalled"); // never delivered, only failed
    }
    List<String> dropped = pool.curate(sb, 0.30, 1, 5, 1);
    assertEquals(List.of("stalled"), dropped);
    assertFalse(pool.candidates().contains("stalled"));
  }
}
