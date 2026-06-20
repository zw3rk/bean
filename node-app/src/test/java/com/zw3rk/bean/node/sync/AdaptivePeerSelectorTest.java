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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The turbo adaptive peer selector (turbo-p2p #4/#5): given the {@link PeerScoreboard}, choose
 * which peer a free fetch slot should (re)connect to — <b>audition</b> un-scored peers first
 * (exploration), then <b>exploit</b> the fastest — and surface the slow tail for eviction. Excludes
 * peers already in use so the N slots spread across distinct servers.
 */
final class AdaptivePeerSelectorTest {

  private static void recordMBs(PeerScoreboard<String> sb, String peer, long mbPerSec) {
    sb.recordFetch(peer, mbPerSec * 1_000_000L, 1_000_000_000L);
  }

  @Test
  void auditionsUnknownPeersBeforeExploiting() {
    PeerScoreboard<String> sb = new PeerScoreboard<>(0.5);
    recordMBs(sb, "a", 100);
    recordMBs(sb, "b", 80);
    AdaptivePeerSelector<String> sel = new AdaptivePeerSelector<>(sb);
    // c has no score yet — it must be auditioned before we keep exploiting a/b.
    assertEquals("c", sel.next(List.of("a", "b", "c"), Set.of()).orElseThrow());
  }

  @Test
  void exploitsTheFastestWhenAllAreKnown() {
    PeerScoreboard<String> sb = new PeerScoreboard<>(0.5);
    recordMBs(sb, "a", 10);
    recordMBs(sb, "b", 100);
    recordMBs(sb, "c", 50);
    AdaptivePeerSelector<String> sel = new AdaptivePeerSelector<>(sb);
    assertEquals("b", sel.next(List.of("a", "b", "c"), Set.of()).orElseThrow());
  }

  @Test
  void excludesPeersAlreadyInUse() {
    PeerScoreboard<String> sb = new PeerScoreboard<>(0.5);
    recordMBs(sb, "a", 100);
    recordMBs(sb, "b", 50);
    recordMBs(sb, "c", 10);
    AdaptivePeerSelector<String> sel = new AdaptivePeerSelector<>(sb);
    // a (fastest) is busy → pick the next best free peer.
    assertEquals("b", sel.next(List.of("a", "b", "c"), Set.of("a")).orElseThrow());
  }

  @Test
  void emptyWhenNothingFreeOrNoCandidates() {
    PeerScoreboard<String> sb = new PeerScoreboard<>(0.5);
    recordMBs(sb, "a", 100);
    AdaptivePeerSelector<String> sel = new AdaptivePeerSelector<>(sb);
    assertTrue(sel.next(List.of("a"), Set.of("a")).isEmpty(), "the only peer is in use");
    assertTrue(sel.next(List.of(), Set.of()).isEmpty(), "no candidates");
  }

  @Test
  void evictionCandidatesAreTheScoredSlowTail() {
    PeerScoreboard<String> sb = new PeerScoreboard<>(0.5);
    recordMBs(sb, "fast", 100);
    recordMBs(sb, "mid", 50);
    recordMBs(sb, "slow", 5);
    AdaptivePeerSelector<String> sel = new AdaptivePeerSelector<>(sb);
    // below 30% of the best (100) ⇒ < 30 MB/s ⇒ only "slow".
    assertEquals(List.of("slow"), sel.evictionCandidates(List.of("fast", "mid", "slow"), 0.30));
  }

  @Test
  void evictionNeverDropsUnauditionedPeers() {
    PeerScoreboard<String> sb = new PeerScoreboard<>(0.5);
    recordMBs(sb, "fast", 100);
    AdaptivePeerSelector<String> sel = new AdaptivePeerSelector<>(sb);
    // "newcomer" has no samples — it must not be evicted (it deserves an audition first).
    assertTrue(sel.evictionCandidates(List.of("fast", "newcomer"), 0.30).isEmpty());
  }
}
