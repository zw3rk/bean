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

import com.zw3rk.bean.network.protocols.peerselection.PeerSelectionAction;
import com.zw3rk.bean.network.protocols.peerselection.PeerSelectionState;
import com.zw3rk.bean.network.protocols.peerselection.PeerSelectionTargets;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The pure shadow computation behind the SHADOW-stage peer-selection governor: given a live
 * snapshot (the desired/connected sets + per-peer freshness/RTT/recency) it builds the {@link
 * PeerSelectionState} per the documented live↔governor mapping, ranks quality, and returns the
 * governor's would-be action — without touching live peer selection. Hand-computed synthetic inputs
 * (the answer is known by construction) drive bean's real {@link
 * com.zw3rk.bean.network.protocols.peerselection.PeerSelectionGovernor}.
 */
final class ShadowGovernorTest {

  private static Set<String> set(String... peers) {
    return new LinkedHashSet<>(List.of(peers));
  }

  /** A snapshot with the given sets, the given tip heights, and no RTT / recency information. */
  private static ShadowGovernor.Snapshot snap(
      Set<String> desired, Set<String> connected, Set<String> localRoots, Map<String, Long> tips) {
    return new ShadowGovernor.Snapshot(desired, connected, localRoots, tips, Map.of(), Map.of());
  }

  // The targets used across the cases: known=desired-ish, established/active small (bean scale).
  private static PeerSelectionTargets targets(int known, int established, int active) {
    return new PeerSelectionTargets(0, known, established, active, 0, 0, 0);
  }

  @Test
  void stateMappingFollowsTheDocumentedRule() {
    // desired={a,b,c}, connected={a,b}, roots={a}. known = desired ∪ connected = {a,b,c};
    // established = active = connected = {a,b}; localRoots = roots ∩ known = {a}; inProgress = the
    // delta this cycle: start={c} (desired, not connected), stop={} (connected ⊆ desired).
    ShadowGovernor.Snapshot s =
        snap(set("a:1", "b:2", "c:3"), set("a:1", "b:2"), set("a:1"), Map.of());
    ShadowGovernor.Decision d = ShadowGovernor.shadow(s, targets(3, 2, 2));
    PeerSelectionState st = d.state();
    assertEquals(3, st.known().size(), "known = desired ∪ connected");
    assertEquals(2, st.established().size(), "established = connected");
    assertEquals(2, st.active().size(), "active = established (connected ≈ active)");
    assertEquals(1, st.localRoots().size(), "localRoots = configured roots ∩ known");
    // c is being started this cycle ⇒ promoteCold in-progress (so the governor won't re-promote it)
    assertEquals(set("c:3"), d.peers(st.inProgress().promoteCold()));
  }

  @Test
  void connectedNotInDesiredIsStillKnownAndEstablished() {
    // A peer the live path is about to STOP (connected, no longer desired) is still connected now,
    // so it is established this instant and recorded as a demoteWarm in-progress (it is leaving).
    ShadowGovernor.Snapshot s = snap(set("a:1"), set("a:1", "b:2"), Set.of(), Map.of());
    ShadowGovernor.Decision d = ShadowGovernor.shadow(s, targets(2, 2, 2));
    PeerSelectionState st = d.state();
    assertTrue(d.peers(st.known()).containsAll(set("a:1", "b:2")), "both are known");
    assertEquals(2, st.established().size(), "both are still connected ⇒ established");
    assertEquals(set("b:2"), d.peers(st.inProgress().demoteWarm()), "b is being stopped");
  }

  @Test
  void overConnectedShadowWouldDemoteTheWorstQualityPeer() {
    // 3 connected, active target 2 ⇒ the governor demotes 1 hot peer — the WORST quality. Quality:
    // freshness primary. a/b at the best tip (100), c lags (90) ⇒ c is worst ⇒ DemoteHot {c}.
    Map<String, Long> tips = new LinkedHashMap<>();
    tips.put("a:1", 100L);
    tips.put("b:2", 100L);
    tips.put("c:3", 90L);
    ShadowGovernor.Snapshot s =
        snap(set("a:1", "b:2", "c:3"), set("a:1", "b:2", "c:3"), Set.of(), tips);
    ShadowGovernor.Decision d = ShadowGovernor.shadow(s, targets(3, 3, 2));
    Optional<PeerSelectionAction> a = d.action();
    assertTrue(
        a.isPresent() && a.get() instanceof PeerSelectionAction.DemoteHot, "would demote hot");
    PeerSelectionAction.DemoteHot demote = (PeerSelectionAction.DemoteHot) a.get();
    assertEquals(set("c:3"), d.peers(demote.peers()), "the laggard is the worst-quality peer");
  }

  @Test
  void rttBreaksAFreshnessTieForDemotion() {
    // a/b/c all at the same tip (freshness ties) ⇒ RTT decides: c has the worst (highest) RTT, so
    // the over-active demotion drops c.
    Map<String, Long> tips = new LinkedHashMap<>();
    tips.put("a:1", 100L);
    tips.put("b:2", 100L);
    tips.put("c:3", 100L);
    Map<String, Double> rtt = new LinkedHashMap<>();
    rtt.put("a:1", 10_000_000.0); // 10ms
    rtt.put("b:2", 20_000_000.0); // 20ms
    rtt.put("c:3", 80_000_000.0); // 80ms — worst
    ShadowGovernor.Snapshot s =
        new ShadowGovernor.Snapshot(
            set("a:1", "b:2", "c:3"), set("a:1", "b:2", "c:3"), Set.of(), tips, rtt, Map.of());
    ShadowGovernor.Decision d = ShadowGovernor.shadow(s, targets(3, 3, 2));
    PeerSelectionAction.DemoteHot demote = (PeerSelectionAction.DemoteHot) d.action().orElseThrow();
    assertEquals(set("c:3"), d.peers(demote.peers()), "the highest-RTT peer is worst");
  }

  @Test
  void underConnectedIsQuiescentBecauseTheLiveDeltaAlreadyCoversTheGap() {
    // desired 3, connected 1, established target 3: the two desired-but-unconnected peers {b,c} are
    // ALREADY being started by the live reconcile this cycle, so the mapping records them as
    // promoteCold IN-PROGRESS. The governor must therefore NOT also ask to promote them — it sees
    // the gap as already being filled and stays quiescent. This is the desired shadow property: the
    // governor confirms the live path's churn rather than duplicating it (the meaningful shadow
    // signal is shedding EXCESS, not re-promoting what is already in flight).
    Map<String, Long> tips = new LinkedHashMap<>();
    tips.put("a:1", 100L);
    ShadowGovernor.Snapshot s = snap(set("a:1", "b:2", "c:3"), set("a:1"), Set.of(), tips);
    ShadowGovernor.Decision d = ShadowGovernor.shadow(s, targets(3, 3, 1));
    assertTrue(
        d.action().isEmpty(),
        "the started peers are in-progress promotions ⇒ no duplicate PromoteCold");
  }

  @Test
  void coldPeersAreStructurallyInFlightSoTheLiveSignalIsDemoteHot() {
    // A property of the documented mapping: cold = known \ established = (desired ∪ connected) \
    // connected = desired \ connected — which is EXACTLY the "starting" delta, recorded as
    // promoteCold in-progress. So the forget-cold / promote-cold candidate sets (which exclude
    // in-progress promotions) are always empty, and PromoteCold/ForgetCold never fire under this
    // mapping. The meaningful shadow signal is therefore DemoteHot: "the live path holds MORE
    // active peers than the governor's active target wants — here is the worst it would shed."
    // known 4, known-target 3 would forget a cold peer IF any cold peer were forgettable — but all
    // 3 cold peers are in-flight, so the only live decision left is over-active demotion (4>2).
    Map<String, Long> tips = new LinkedHashMap<>();
    tips.put("a:1", 100L);
    tips.put("b:2", 95L);
    tips.put("c:3", 92L);
    tips.put("d:4", 88L);
    ShadowGovernor.Snapshot s =
        snap(set("a:1", "b:2", "c:3", "d:4"), set("a:1", "b:2", "c:3", "d:4"), Set.of(), tips);
    ShadowGovernor.Decision d = ShadowGovernor.shadow(s, targets(3, 3, 2));
    Optional<PeerSelectionAction> a = d.action();
    assertTrue(
        a.isPresent() && a.get() instanceof PeerSelectionAction.DemoteHot,
        "over-active shed is the live signal");
    PeerSelectionAction.DemoteHot demote = (PeerSelectionAction.DemoteHot) a.get();
    // active 4 > target 2 ⇒ shed the 2 worst (d=88 then c=92).
    assertEquals(set("d:4", "c:3"), d.peers(demote.peers()), "the two worst peers are shed");
  }

  @Test
  void withinTargetIsQuiescent() {
    // connected == desired == both targets ⇒ nothing to do.
    ShadowGovernor.Snapshot s = snap(set("a:1", "b:2"), set("a:1", "b:2"), Set.of(), Map.of());
    ShadowGovernor.Decision d = ShadowGovernor.shadow(s, targets(2, 2, 2));
    assertTrue(d.action().isEmpty(), "the shadow is quiescent within target");
  }

  @Test
  void localRootsAreNeverDemotedEvenWhenWorst() {
    // 3 connected, active target 2; the WORST quality peer (the laggard a) is a LOCAL ROOT, so the
    // governor must demote a non-root (b or c) instead — local roots are protected.
    Map<String, Long> tips = new LinkedHashMap<>();
    tips.put("a:1", 80L); // worst, but a root
    tips.put("b:2", 100L);
    tips.put("c:3", 90L);
    ShadowGovernor.Snapshot s =
        snap(set("a:1", "b:2", "c:3"), set("a:1", "b:2", "c:3"), set("a:1"), tips);
    ShadowGovernor.Decision d = ShadowGovernor.shadow(s, targets(3, 3, 2));
    PeerSelectionAction.DemoteHot demote = (PeerSelectionAction.DemoteHot) d.action().orElseThrow();
    assertFalse(d.peers(demote.peers()).contains("a:1"), "the local root is never demoted");
    assertEquals(set("c:3"), d.peers(demote.peers()), "the worst NON-root peer is demoted");
  }

  @Test
  void aThrowingSnapshotIsNotProducedHere_pureComputeNeverThrowsOnSaneInput() {
    // The pure compute must be total over the live mapping: an empty everything is quiescent, not a
    // crash (the loop relies on this; the exception-isolation test covers the genuinely-throwing
    // path).
    ShadowGovernor.Decision d =
        ShadowGovernor.shadow(snap(Set.of(), Set.of(), Set.of(), Map.of()), targets(0, 0, 0));
    assertTrue(d.action().isEmpty());
    assertTrue(d.state().known().isEmpty(), "an empty live snapshot maps to the empty state");
  }
}
