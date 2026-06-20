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

import com.zw3rk.bean.network.protocols.Point;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The from-genesis sync's resume intersect (M8-net #28): a restart must intersect the header stream
 * at the stored tip so it streams only the new blocks — never re-stream from origin onto a
 * non-empty store (which re-fetches the whole chain and re-appends what is already stored).
 */
final class FromGenesisSyncTest {

  @Test
  void resumeIntersectIsTheStoredTipWhenResuming() {
    Point tip = Point.at(4_500_000L, new byte[] {1, 2, 3});
    assertEquals(
        List.of(tip),
        FromGenesisSync.resumeIntersect(Optional.of(tip)),
        "a resume intersects at the stored tip, not origin");
  }

  @Test
  void resumeIntersectIsOriginForAFreshStore() {
    assertEquals(
        List.of(Point.ORIGIN),
        FromGenesisSync.resumeIntersect(Optional.empty()),
        "a fresh store starts the header stream at origin");
  }

  // Fix B — head-of-line hedge decision (turbo-p2p): re-fetch the stuck nextSeq unit when a
  // straggler is stalling the in-order store and later units have piled in the reorder buffer.

  @Test
  void hedgesWhenAStragglerStallsTheInOrderStore() {
    // nextSeq not ready, 30 later units piled (≥ threshold 24), nextSeq is in-flight, not hedged.
    assertTrue(FromGenesisSync.shouldHedge(false, 30, true, false, 24));
  }

  @Test
  void doesNotHedgeWhenNextUnitIsReady() {
    assertFalse(FromGenesisSync.shouldHedge(true, 30, true, false, 24), "ready ⇒ just drain it");
  }

  @Test
  void doesNotHedgeBelowThePileupThreshold() {
    assertFalse(
        FromGenesisSync.shouldHedge(false, 10, true, false, 24), "not enough piled behind it");
  }

  @Test
  void doesNotHedgeWhenNextUnitIsNotYetAssigned() {
    // nextSeq isn't in flight (the header hasn't produced it) — there's nothing to re-fetch.
    assertFalse(FromGenesisSync.shouldHedge(false, 30, false, false, 24));
  }

  @Test
  void doesNotReHedgeAnAlreadyHedgedUnit() {
    assertFalse(FromGenesisSync.shouldHedge(false, 30, true, true, 24));
  }

  // Header-pace fix (M8-net #31): the single header connection's PEER is the bottleneck/variance
  // source (a slow header peer paced the whole sync at 21 MB/s; a fast one gave 38). The header now
  // (a) connects to KNOWN-FAST peers first (graded by fetch throughput — a fast fetch peer is a
  // fast
  // header peer) and (b) proactively migrates off a slow peer to a decisively-faster one.

  @Test
  void headerPrefersKnownFastPeersThenTheUnscored() {
    PeerScoreboard<String> sb = PeerScoreboard.withDefaultAlpha();
    sb.recordFetch("fast", 100_000_000L, 1_000_000_000L); // 100 MB/s
    sb.recordFetch("slow", 10_000_000L, 1_000_000_000L); //  10 MB/s
    // Mixed pool: two graded peers interleaved with two unscored (cold) ones.
    List<String> order =
        FromGenesisSync.headerCandidateOrder(List.of("slow", "u1", "fast", "u2"), sb, 0);
    assertEquals(
        List.of("fast", "slow"),
        order.subList(0, 2),
        "graded peers come first, fastest first (exploit the scoreboard)");
    assertEquals(
        Set.of("u1", "u2"), Set.copyOf(order.subList(2, 4)), "then the unscored cold peers");
  }

  @Test
  void headerRotatesUnscoredPeersAcrossReconnectsForFastStartup() {
    // Cold start (empty scoreboard) must still cycle the pool so a stalled peer doesn't wedge
    // startup — the rotation seed advances the first-tried peer each reconnect.
    PeerScoreboard<String> sb = PeerScoreboard.withDefaultAlpha();
    assertEquals("a", FromGenesisSync.headerCandidateOrder(List.of("a", "b", "c"), sb, 0).get(0));
    assertEquals("b", FromGenesisSync.headerCandidateOrder(List.of("a", "b", "c"), sb, 1).get(0));
    assertEquals("c", FromGenesisSync.headerCandidateOrder(List.of("a", "b", "c"), sb, 2).get(0));
  }

  @Test
  void upgradesTheHeaderToADecisivelyFasterPeer() {
    // current 20 MB/s, a known 50 MB/s peer (≥ 1.5×) → migrate.
    assertTrue(FromGenesisSync.shouldUpgradeHeader(20e6, 50e6, 1.5));
  }

  @Test
  void doesNotUpgradeForAMarginallyFasterPeer() {
    // current 40, best 50 — only 1.25×, below the churn-guard ratio.
    assertFalse(FromGenesisSync.shouldUpgradeHeader(40e6, 50e6, 1.5));
  }

  @Test
  void upgradesAnUngradedHeaderPeerToAKnownFastOne() {
    // The header peer is typically NOT fetch-graded (score 0); any known-fast peer beats it.
    assertTrue(FromGenesisSync.shouldUpgradeHeader(0.0, 50e6, 1.5));
  }

  @Test
  void doesNotUpgradeWhenNothingIsGradedYet() {
    assertFalse(FromGenesisSync.shouldUpgradeHeader(0.0, 0.0, 1.5), "no known peer to move to");
  }
}
