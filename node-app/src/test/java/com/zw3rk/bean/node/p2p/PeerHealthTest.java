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

import com.zw3rk.bean.node.p2p.PeerHealth.Observation;
import com.zw3rk.bean.node.p2p.PeerHealth.Thresholds;
import com.zw3rk.bean.node.p2p.PeerHealth.Verdict;
import java.util.List;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Fast peer-quality eviction classifier (lode/plan/peer-fast-eviction.md). A peer is evicted when
 * it falls sustainedly behind <em>the other peers</em> (relative signal — a quiet network never
 * triggers it) or goes silent; the strict best peer and a {@code minKeep} floor are protected.
 */
final class PeerHealthTest {

  // lagBlocks=3, lagGrace=8s, silent=30s, minKeep=4
  private static final Thresholds T = new Thresholds(3, 8_000, 30_000, 4);
  private static final long NOW = 1_000_000L;

  private static Observation peer(String id, long height, long lastAdvance, long firstSeen) {
    return new Observation(id, OptionalLong.of(height), lastAdvance, firstSeen);
  }

  private static Observation noHeader(String id, long firstSeen) {
    return new Observation(id, OptionalLong.empty(), firstSeen, firstSeen);
  }

  @Test
  void healthyPeerAtTheTipIsKept() {
    // at best height, advanced 1s ago
    assertEquals(Verdict.HEALTHY, PeerHealth.verdict(peer("a", 100, NOW - 1_000, 0), 100, NOW, T));
  }

  @Test
  void aPeerSustainedlyBehindTheBestIsEvicted() {
    // 5 behind the best (>= 3) and no advance for 10s (>= 8s grace)
    assertEquals(
        Verdict.EVICT_LAGGING, PeerHealth.verdict(peer("a", 95, NOW - 10_000, 0), 100, NOW, T));
  }

  @Test
  void aPeerThatJustFellBehindIsGivenGrace() {
    // 5 behind but advanced 2s ago — within grace, not yet evicted (might be momentary jitter)
    assertEquals(Verdict.HEALTHY, PeerHealth.verdict(peer("a", 95, NOW - 2_000, 0), 100, NOW, T));
  }

  @Test
  void aPeerOnlyOneOrTwoBlocksBehindIsKept() {
    // 2 behind (< lagBlocks=3) even if it has not advanced in a while — normal propagation jitter
    assertEquals(Verdict.HEALTHY, PeerHealth.verdict(peer("a", 98, NOW - 20_000, 0), 100, NOW, T));
  }

  @Test
  void aPeerThatDeliveredNothingForTooLongIsEvictedSilent() {
    assertEquals(
        Verdict.EVICT_SILENT, PeerHealth.verdict(noHeader("a", NOW - 40_000), 100, NOW, T));
  }

  @Test
  void aFreshlyConnectedPeerWithoutHeadersGetsAConnectGrace() {
    assertEquals(Verdict.HEALTHY, PeerHealth.verdict(noHeader("a", NOW - 10_000), 100, NOW, T));
  }

  // ---- the eviction selector (set-level: floor + best-protection + quiet network) ----

  @Test
  void aQuietNetworkEvictsNobody() {
    // every peer at the same height (== best), none advanced for a long time: all lag 0
    var peers =
        List.of(
            peer("a", 100, NOW - 60_000, 0),
            peer("b", 100, NOW - 60_000, 0),
            peer("c", 100, NOW - 60_000, 0),
            peer("d", 100, NOW - 60_000, 0),
            peer("e", 100, NOW - 60_000, 0));
    assertTrue(PeerHealth.evictions(peers, 100, NOW, T).isEmpty());
  }

  @Test
  void aSingleLaggingPeerAmongHealthyOnesIsEvicted() {
    var peers =
        List.of(
            peer("best", 100, NOW - 1_000, 0),
            peer("ok1", 100, NOW - 1_000, 0),
            peer("ok2", 99, NOW - 1_000, 0),
            peer("ok3", 100, NOW - 1_000, 0),
            peer("slow", 90, NOW - 12_000, 0));
    assertEquals(Set.of("slow"), PeerHealth.evictions(peers, 100, NOW, T));
  }

  @Test
  void theBestPeerIsNeverEvictedEvenIfItStoppedAdvancing() {
    // 'best' defines bestHeight=100; it has lag 0 so it is never lagging regardless of advance age
    var peers = List.of(peer("best", 100, NOW - 120_000, 0));
    assertTrue(PeerHealth.evictions(peers, 100, NOW, T).isEmpty());
  }

  @Test
  void theMinKeepFloorIsRespectedWhenManyPeersAreBad() {
    // 6 peers, 5 of them badly lagging; minKeep=4 ⇒ may evict at most 6-4 = 2 (the two worst)
    var peers =
        List.of(
            peer("best", 100, NOW - 1_000, 0),
            peer("b80", 80, NOW - 20_000, 0),
            peer("b70", 70, NOW - 20_000, 0),
            peer("b60", 60, NOW - 20_000, 0),
            peer("b50", 50, NOW - 20_000, 0),
            peer("b40", 40, NOW - 20_000, 0));
    Set<String> evicted = PeerHealth.evictions(peers, 100, NOW, T);
    assertEquals(2, evicted.size(), "capped at count-minKeep = 2");
    // the two most-behind are dropped
    assertTrue(evicted.contains("b40") && evicted.contains("b50"));
    assertFalse(evicted.contains("best"));
  }

  @Test
  void theFloorEvictsNobodyWhenPeerCountEqualsMinKeep() {
    // count == minKeep=4 ⇒ cap=0: even though every peer is badly lagging, none may be dropped this
    // tick (the top-up reconcile must first add fresh peers before more can be evicted).
    var peers =
        List.of(
            peer("best", 100, NOW - 1_000, 0),
            peer("b50", 50, NOW - 20_000, 0),
            peer("b40", 40, NOW - 20_000, 0),
            peer("b30", 30, NOW - 20_000, 0));
    assertTrue(PeerHealth.evictions(peers, 100, NOW, T).isEmpty());
  }

  @Test
  void silentPeersAreEvictedAheadOfMerelyLaggingOnesUnderTheFloor() {
    // count=5, minKeep=4 ⇒ at most 1 eviction; a dead/silent peer outranks a lagging one
    var peers =
        List.of(
            peer("best", 100, NOW - 1_000, 0),
            peer("ok", 100, NOW - 1_000, 0),
            peer("ok2", 100, NOW - 1_000, 0),
            peer("lag", 90, NOW - 12_000, 0),
            noHeader("dead", NOW - 40_000));
    assertEquals(Set.of("dead"), PeerHealth.evictions(peers, 100, NOW, T));
  }

  // ---- field-relative lag grace (residual hub-and-spoke tip-lag fix) ----

  @Test
  void aPeerKeepingPaceWithASlowFieldIsNotLagEvicted() {
    // Slow/bursty single-upstream net: the FIELD (best) itself last advanced 4 s ago; this peer is
    // 3 behind and last advanced 9 s ago — so 9 s > 8 s in WALL-CLOCK (the legacy gate evicts it),
    // yet only 5 s behind the field's OWN progress (< 8 s grace), so it kept pace. Evicting it
    // would
    // be pointless churn on a hub whose lanes are the same chain, discarding its fragment. The
    // field-relative gate keeps it; the legacy wall-clock gate is the churn bug.
    long fieldLastAdvance = NOW - 4_000; // the frontier last moved 4 s ago (blocks are spaced out)
    Observation keepingPace = peer("a", 97, NOW - 9_000, 0); // 3 behind, advanced 9 s ago
    assertEquals(
        Verdict.EVICT_LAGGING,
        PeerHealth.verdict(keepingPace, 100, NOW, T), // wall-clock: 9 s >= 8 s ⇒ the churn eviction
        "the legacy wall-clock gate evicts a keeping-pace peer (the churn bug)");
    assertEquals(
        Verdict.HEALTHY,
        PeerHealth.verdict(keepingPace, 100, NOW, fieldLastAdvance, T), // field-relative: 5 s < 8 s
        "a peer within grace of the field's own advance is not lag-evicted");
  }

  @Test
  void aPeerFallingGraceBehindTheFieldsProgressIsStillEvicted() {
    // The field advanced 1 s ago (fast climb); this peer last advanced 12 s ago and is 5 behind.
    // Relative to the field's progress it fell 11 s behind (>= 8 s grace) ⇒ genuinely lagging.
    long fieldLastAdvance = NOW - 1_000;
    assertEquals(
        Verdict.EVICT_LAGGING,
        PeerHealth.verdict(peer("a", 95, NOW - 12_000, 0), 100, NOW, fieldLastAdvance, T));
  }

  @Test
  void fieldRelativeGraceNeverEvictsMoreAggressivelyThanWallClock() {
    // fieldLastAdvance <= now always, so the field-relative staleness <= the wall-clock staleness:
    // a peer the wall-clock gate keeps (advanced 2 s ago) can never be field-relative-evicted.
    Observation fresh = peer("a", 90, NOW - 2_000, 0); // 10 behind but advanced 2 s ago
    assertEquals(Verdict.HEALTHY, PeerHealth.verdict(fresh, 100, NOW, T)); // wall-clock keeps it
    assertEquals(
        Verdict.HEALTHY, PeerHealth.verdict(fresh, 100, NOW, NOW - 30_000, T)); // still kept
  }

  // ---- Increment 3 (adoption-latency.md Part B): slow-tip eviction by tip-delivery latency ----

  // As T, but with the slow-tip lag threshold enabled at 4 s.
  private static final Thresholds TIP = new Thresholds(3, 8_000, 30_000, 4, OptionalLong.of(4_000));

  /** A peer AT the best height (0 blocks behind) but delivering that tip {@code tipLag} ms late. */
  private static Observation onChainButSlow(String id, double tipLagMillis) {
    return new Observation(
        id, OptionalLong.of(100), NOW - 1_000, 0, OptionalDouble.of(tipLagMillis));
  }

  @Test
  void aChronicallySlowTipPeerIsEvictedEvenThoughItIsNotBlocksBehind() {
    // On the right chain (lag 0 blocks ⇒ clears the coarse 3-block gate), but 6 s behind the field
    // in HANDING us each tip — exactly the chronic-slow-peer that drags the producer's tip.
    assertEquals(
        Verdict.EVICT_SLOW_TIP, PeerHealth.verdict(onChainButSlow("slow", 6_000), 100, NOW, TIP));
  }

  @Test
  void slowTipEvictionIsOffUnderTheDefaultThresholds() {
    // The legacy 4-arg thresholds leave the slow-tip gate disabled ⇒ byte-identical: the same
    // on-chain-but-slow peer is HEALTHY (only the coarse gates apply).
    assertEquals(Verdict.HEALTHY, PeerHealth.verdict(onChainButSlow("slow", 6_000), 100, NOW, T));
  }

  @Test
  void aFastDelivererIsNeverSlowTipEvicted() {
    // 500 ms behind the field is well within the tiebreak window — a fast, keep-worthy peer.
    assertEquals(Verdict.HEALTHY, PeerHealth.verdict(onChainButSlow("fast", 500), 100, NOW, TIP));
  }

  @Test
  void aPeerWithNoTipLagSampleYetIsNotSlowTipEvicted() {
    // No EWMA sample (empty) ⇒ hysteresis: never slow-tip-evict on missing data.
    assertEquals(
        Verdict.HEALTHY, PeerHealth.verdict(peer("nosample", 100, NOW - 1_000, 0), 100, NOW, TIP));
  }

  @Test
  void slowTipPeersAreEvictedBehindSilentAndLaggingButAheadOfHealthy() {
    // count=6, minKeep=4 ⇒ at most 2 evictions; ranking silent > lagging > slow-tip. The dead peer
    // and the grossly-lagging peer go first; the merely-slow-tip peer survives this tick.
    var peers =
        List.of(
            peer("best", 100, NOW - 1_000, 0),
            peer("ok", 100, NOW - 1_000, 0),
            onChainButSlow("slowtip", 9_000),
            peer("lag", 88, NOW - 12_000, 0),
            noHeader("dead", NOW - 40_000),
            peer("ok2", 100, NOW - 1_000, 0));
    assertEquals(Set.of("dead", "lag"), PeerHealth.evictions(peers, 100, NOW, TIP));
  }

  @Test
  void aSlowTipPeerIsEvictedWhenItIsTheWorstAndTheFloorAllows() {
    // Only the slow-tip peer is unhealthy; minKeep=4, count=5 ⇒ it is dropped.
    var peers =
        List.of(
            peer("best", 100, NOW - 1_000, 0),
            peer("ok", 100, NOW - 1_000, 0),
            peer("ok2", 100, NOW - 1_000, 0),
            peer("ok3", 100, NOW - 1_000, 0),
            onChainButSlow("slowtip", 9_000));
    assertEquals(Set.of("slowtip"), PeerHealth.evictions(peers, 100, NOW, TIP));
  }
}
