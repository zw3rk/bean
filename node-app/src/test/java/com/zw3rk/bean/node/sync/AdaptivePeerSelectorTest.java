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

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToIntFunction;
import org.junit.jupiter.api.Test;

/**
 * The turbo adaptive peer selector (turbo-p2p #3/#4/#5): over the {@link PeerScoreboard} it picks
 * which peer a free fetch slot should connect to and whether a slot on a slow peer should upgrade.
 *
 * <ul>
 *   <li>{@link AdaptivePeerSelector#next} — audition un-scored peers first, then exploit the
 *       fastest; a peer is available only while its connection count is below {@code maxPerPeer},
 *       so fast peers can take <b>several</b> connections (concurrency sizing — the achievable
 *       "deeper fetches", since BlockFetch is one batch per connection: parallel single-range
 *       connections fill the bandwidth-delay product to a fast server).
 *   <li>{@link AdaptivePeerSelector#upgradeFor} — the fastest free peer that is clearly faster than
 *       a slot's current peer (drop-slow that <b>cannot churn</b>: every move is a strict upgrade
 *       to a known-faster peer; empty ⇒ keep the current peer).
 * </ul>
 */
final class AdaptivePeerSelectorTest {

  private static void recordMBs(PeerScoreboard<String> sb, String peer, long mbPerSec) {
    sb.recordFetch(peer, mbPerSec * 1_000_000L, 1_000_000_000L);
  }

  /** A connection-count function backed by a plain map (0 when absent). */
  private static ToIntFunction<String> conns(Map<String, Integer> m) {
    return p -> m.getOrDefault(p, 0);
  }

  @Test
  void auditionsUnknownPeersBeforeExploiting() {
    PeerScoreboard<String> sb = new PeerScoreboard<>(0.5);
    recordMBs(sb, "a", 100);
    recordMBs(sb, "b", 80);
    AdaptivePeerSelector<String> sel = new AdaptivePeerSelector<>(sb);
    assertEquals("c", sel.next(List.of("a", "b", "c"), conns(Map.of()), 1).orElseThrow());
  }

  @Test
  void exploitsTheFastestWhenAllKnown() {
    PeerScoreboard<String> sb = new PeerScoreboard<>(0.5);
    recordMBs(sb, "a", 10);
    recordMBs(sb, "b", 100);
    recordMBs(sb, "c", 50);
    AdaptivePeerSelector<String> sel = new AdaptivePeerSelector<>(sb);
    assertEquals("b", sel.next(List.of("a", "b", "c"), conns(Map.of()), 1).orElseThrow());
  }

  @Test
  void concurrencySizing_fastPeerTakesMultipleConnsUpToCap() {
    PeerScoreboard<String> sb = new PeerScoreboard<>(0.5);
    recordMBs(sb, "fast", 100);
    recordMBs(sb, "slow", 10);
    AdaptivePeerSelector<String> sel = new AdaptivePeerSelector<>(sb);
    Map<String, Integer> c = new HashMap<>();
    // With maxPerPeer=2, the fastest peer is picked again for a 2nd connection (deeper fetches).
    c.put("fast", 1);
    assertEquals("fast", sel.next(List.of("fast", "slow"), conns(c), 2).orElseThrow());
    // Once fast is at the cap, the next slot falls to the slower peer.
    c.put("fast", 2);
    assertEquals("slow", sel.next(List.of("fast", "slow"), conns(c), 2).orElseThrow());
  }

  @Test
  void emptyWhenEveryPeerAtCap() {
    PeerScoreboard<String> sb = new PeerScoreboard<>(0.5);
    recordMBs(sb, "a", 100);
    AdaptivePeerSelector<String> sel = new AdaptivePeerSelector<>(sb);
    assertTrue(sel.next(List.of("a"), conns(Map.of("a", 1)), 1).isEmpty());
    assertTrue(sel.next(List.of(), conns(Map.of()), 1).isEmpty());
  }

  @Test
  void upgradeFor_movesOffASlowPeerToAKnownFasterFreeOne() {
    PeerScoreboard<String> sb = new PeerScoreboard<>(0.5);
    recordMBs(sb, "slow", 10);
    recordMBs(sb, "fast", 100);
    AdaptivePeerSelector<String> sel = new AdaptivePeerSelector<>(sb);
    // On "slow", a 2x-or-better free known peer exists ⇒ upgrade to it.
    assertEquals(
        "fast",
        sel.upgradeFor("slow", List.of("slow", "fast"), conns(Map.of("slow", 1)), 2, 2.0)
            .orElseThrow());
  }

  @Test
  void upgradeFor_emptyWhenNoClearlyFasterFreePeer() {
    PeerScoreboard<String> sb = new PeerScoreboard<>(0.5);
    recordMBs(sb, "cur", 50);
    recordMBs(sb, "marginal", 60); // < 2x faster
    recordMBs(sb, "fastButFull", 100);
    AdaptivePeerSelector<String> sel = new AdaptivePeerSelector<>(sb);
    Map<String, Integer> c = new HashMap<>();
    c.put("cur", 1);
    c.put("fastButFull", 2); // at cap → not available
    // marginal isn't 2x faster; fastButFull is capped; an unknown is NOT an upgrade (no samples).
    assertTrue(
        sel.upgradeFor(
                "cur", List.of("cur", "marginal", "fastButFull", "unknown"), conns(c), 2, 2.0)
            .isEmpty());
  }

  @Test
  void upgradeFor_emptyWhenCurrentIsAlreadyFastest() {
    PeerScoreboard<String> sb = new PeerScoreboard<>(0.5);
    recordMBs(sb, "cur", 100);
    recordMBs(sb, "other", 40);
    AdaptivePeerSelector<String> sel = new AdaptivePeerSelector<>(sb);
    assertTrue(
        sel.upgradeFor("cur", List.of("cur", "other"), conns(Map.of("cur", 1)), 2, 2.0).isEmpty());
  }
}
