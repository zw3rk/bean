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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.peerselection.MutablePeerMetrics;
import com.zw3rk.bean.network.protocols.peerselection.PeerSelectionAction;
import com.zw3rk.bean.node.MultiPeerFollower.Delta;
import com.zw3rk.bean.node.MultiPeerFollower.RttView;
import com.zw3rk.bean.node.NodeConfig.PeerGovernorMode;
import com.zw3rk.bean.node.p2p.ShadowGovernor;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The SHADOW-stage governor hook in {@link MultiPeerFollower}: it must COMPUTE + LOG the governor's
 * would-be decision while leaving live peer selection byte-identical. The two safety tests are the
 * crux — non-invasiveness (SHADOW == OFF for the live decision + inputs untouched) and exception
 * isolation (a throwing shadow never disrupts the loop). The shadow step is package-visible + pure
 * w.r.t. live state (it takes copies), so the safety properties are deterministically testable
 * without spinning the threaded follow loop, like {@link MultiPeerFollower#delta}.
 */
final class MultiPeerFollowerShadowTest {

  private static Set<String> set(String... peers) {
    return new LinkedHashSet<>(List.of(peers));
  }

  /** An RTT view backed by a fixed map (nanos), like the live tracker's smoothed reading. */
  private static RttView rtt(Map<String, Double> nanos) {
    return p -> {
      Double v = nanos.get(p);
      return v == null ? OptionalDouble.empty() : OptionalDouble.of(v);
    };
  }

  // --- the critical non-invasiveness safety property ---

  @Test
  void shadowModeLeavesTheLiveChurnDecisionByteIdenticalToOff() {
    Set<String> connected = set("a:1", "b:2", "c:3");
    Set<String> desired = set("b:2", "c:3", "d:4");
    // The live decision is the pure delta — it must be identical whether or not the shadow runs.
    Delta baseline = MultiPeerFollower.delta(connected, desired);
    // Run a full SHADOW computation over the same inputs; it must NOT change the live delta.
    MultiPeerFollower.shadowDecision(
        PeerGovernorMode.SHADOW, desired, connected, set("a:1"), Map.of(), Map.of(), rtt(Map.of()));
    Delta afterShadow = MultiPeerFollower.delta(connected, desired);
    assertEquals(
        List.copyOf(baseline.toStart()),
        List.copyOf(afterShadow.toStart()),
        "SHADOW does not change which peers the live path starts");
    assertEquals(
        List.copyOf(baseline.toStop()),
        List.copyOf(afterShadow.toStop()),
        "SHADOW does not change which peers the live path stops");
  }

  @Test
  void shadowDoesNotMutateItsInputCollections() {
    // The shadow takes immutable copies; given mutable inputs it must leave them untouched (it can
    // never reach into live sets/maps to alter selection).
    Set<String> desired = new LinkedHashSet<>(set("a:1", "b:2", "c:3"));
    Set<String> connected = new LinkedHashSet<>(set("a:1", "b:2", "c:3", "d:4"));
    Set<String> roots = new LinkedHashSet<>(set("a:1"));
    Map<String, Long> tips = new LinkedHashMap<>();
    tips.put("a:1", 100L);
    Map<String, Long> served = new LinkedHashMap<>();
    served.put("a:1", 5L);
    Set<String> desiredBefore = Set.copyOf(desired);
    Set<String> connectedBefore = Set.copyOf(connected);
    MultiPeerFollower.shadowDecision(
        PeerGovernorMode.SHADOW, desired, connected, roots, tips, served, rtt(Map.of()));
    assertEquals(desiredBefore, desired, "desired set is not mutated by the shadow");
    assertEquals(connectedBefore, connected, "connected set is not mutated by the shadow");
    assertEquals(1, tips.size(), "tip map is not mutated by the shadow");
    assertEquals(1, served.size(), "served map is not mutated by the shadow");
  }

  @Test
  void offModeDoesNotComputeAnything() {
    // OFF ⇒ the shadow returns empty without computing (zero overhead, no log).
    Optional<ShadowGovernor.Decision> d =
        MultiPeerFollower.shadowDecision(
            PeerGovernorMode.OFF,
            set("a:1"),
            set("a:1", "b:2", "c:3"),
            Set.of(),
            Map.of(),
            Map.of(),
            rtt(Map.of()));
    assertTrue(d.isEmpty(), "OFF mode performs no shadow computation");
  }

  // --- the critical exception-isolation safety property ---

  @Test
  void aThrowingRttViewIsSwallowedAndNeverDisruptsTheLoop() {
    RttView boom =
        p -> {
          throw new IllegalStateException("synthetic RTT failure");
        };
    Set<String> connected = set("a:1", "b:2", "c:3");
    Set<String> desired = set("b:2", "c:3", "d:4");
    // The shadow must NOT propagate the failure...
    assertDoesNotThrow(
        () ->
            MultiPeerFollower.shadowDecision(
                PeerGovernorMode.SHADOW, desired, connected, Set.of(), Map.of(), Map.of(), boom),
        "a shadow exception is logged and swallowed, never propagated into the follow loop");
    // ...and the live decision over the same inputs is unaffected.
    Delta d = MultiPeerFollower.delta(connected, desired);
    assertEquals(List.of("d:4"), List.copyOf(d.toStart()));
    assertEquals(List.of("a:1"), List.copyOf(d.toStop()));
  }

  // --- the shadow actually computes the right would-be action when it runs ---

  @Test
  void shadowComputesTheGovernorsWouldBeDemotionOfTheWorstPeer() {
    // The shadow targets active = desired.size() (shadowTargets). So the over-active shed fires
    // when the live path holds MORE connected peers than this cycle's desired sample — exactly the
    // churn case where a peer being stopped is still connected. desired={a,b} (active target 2),
    // connected={a,b,c} (3) ⇒ active 3 > 2 ⇒ shed the worst (the laggard c). c is being stopped
    // (a demoteWarm in-progress), which does NOT suppress the over-active DemoteHot.
    Map<String, Long> tips = new LinkedHashMap<>();
    tips.put("a:1", 100L);
    tips.put("b:2", 100L);
    tips.put("c:3", 90L); // worst by freshness
    Optional<ShadowGovernor.Decision> decision =
        MultiPeerFollower.shadowDecision(
            PeerGovernorMode.SHADOW,
            set("a:1", "b:2"),
            set("a:1", "b:2", "c:3"),
            Set.of(),
            tips,
            Map.of(),
            rtt(Map.of()));
    assertTrue(decision.isPresent(), "SHADOW computes a decision");
    ShadowGovernor.Decision d = decision.get();
    assertTrue(
        d.action().isPresent() && d.action().get() instanceof PeerSelectionAction.DemoteHot,
        "the would-be action sheds an over-active peer");
    assertEquals(set("c:3"), d.actionPeers(), "it would shed the worst-quality peer");
  }

  @Test
  void shadowTargetsAreBeanScaledAndDocumented() {
    // The shadow targets are constants scaled to bean's followed set (~20). Active < the typical
    // followed count so the over-active shed signal is exercised; sanity the invariant holds.
    var t = MultiPeerFollower.shadowTargets(20);
    assertTrue(t.active() <= t.established(), "active ≤ established");
    assertTrue(t.established() <= t.known(), "established ≤ known");
    assertFalse(t.known() == 0, "known target is non-trivial");
    // #64 warm/hot: the warm-pool targets FIX active = HOT_TARGET (20) strictly below the
    // oversampled established (warm) target (⌈1.5×20⌉ = 30), so the over-active DemoteHot fires
    // against the HOT set whenever it exceeds the ceiling — active = HOT_TARGET < established.
    var w = MultiPeerFollower.warmPoolTargets(20);
    assertEquals(20, w.active(), "active = HOT_TARGET (the fixed hot ceiling, not desired.size())");
    assertEquals(30, w.established(), "established = WARM_TARGET = ceil(1.5 × HOT_TARGET)");
    assertTrue(w.active() < w.established(), "active = HOT_TARGET < established = WARM_TARGET");
    assertEquals(30, MultiPeerFollower.warmTarget(20), "warmTarget(20) = ⌈1.5×20⌉ = 30");
  }

  /**
   * #64 warm/hot split — the genuine split. With {@code active = hot ⊊ established = connected} and
   * {@code warmPoolTargets} (active = HOT_TARGET), the governor's over-active {@code DemoteHot}
   * fires against the HOT set and sheds the worst-quality HOT peer — never a warm one (a warm peer
   * is not active, so never a DemoteHot candidate, even though it ranks worse). Before the split
   * (active == established) this signal only fired on churn transients; the split makes it the
   * meaningful warm/hot quality trim.
   */
  @Test
  void warmHotSplitDemotesTheWorstHotPeerNotAWarmOne() {
    // established (connected) = 5, hot (active) = 3; warmPoolTargets(2) ⇒ active target 2 < the hot
    // count 3 ⇒ shed 1 hot peer by quality. The warm peers w1/w2 are far behind but NOT active.
    Set<String> connected = set("h1:1", "h2:2", "h3:3", "w1:4", "w2:5");
    Set<String> hot = set("h1:1", "h2:2", "h3:3");
    Map<String, Long> tips = new LinkedHashMap<>();
    tips.put("h1:1", 100L);
    tips.put("h2:2", 100L);
    tips.put("h3:3", 90L); // worst among the hot set
    tips.put("w1:4", 10L); // a warm peer far behind — but not active ⇒ never a DemoteHot candidate
    tips.put("w2:5", 10L);
    ShadowGovernor.Snapshot s =
        new ShadowGovernor.Snapshot(connected, connected, hot, Set.of(), tips, Map.of(), Map.of());
    ShadowGovernor.Decision d = ShadowGovernor.shadow(s, MultiPeerFollower.warmPoolTargets(2));
    assertTrue(
        d.action().isPresent() && d.action().get() instanceof PeerSelectionAction.DemoteHot,
        "the over-active trim fires against the hot set (active = hot > target)");
    assertEquals(set("h3:3"), d.actionPeers(), "it sheds the worst HOT peer, never a warm one");
    assertFalse(d.actionPeers().contains("w1:4"), "a warm peer is never a DemoteHot candidate");
  }

  // --- FLAG/ENFORCE: the governor's decision is APPLIED (the trim), not just logged (#59) ---

  @Test
  void governorTrimDropsADesiredPeerTheGovernorWouldDemote() {
    // desired={a,b} (active target 2), connected={a,b,c} (3 > 2). a is the worst by freshness, so
    // the governor's DemoteHot picks a — and a IS in desired, so FLAG/ENFORCE trim it (reconcile
    // then stops it). This is the live behaviour change vs SHADOW (which only logs the same).
    Map<String, Long> tips = new LinkedHashMap<>();
    tips.put("a:1", 90L); // worst by freshness
    tips.put("b:2", 100L);
    tips.put("c:3", 100L);
    Set<String> desired = set("a:1", "b:2");
    Optional<ShadowGovernor.Decision> decision =
        MultiPeerFollower.shadowDecision(
            PeerGovernorMode.FLAG,
            desired,
            set("a:1", "b:2", "c:3"),
            Set.of(),
            tips,
            Map.of(),
            rtt(Map.of()));
    assertTrue(
        decision.isPresent()
            && decision.get().action().get() instanceof PeerSelectionAction.DemoteHot,
        "FLAG computes a DemoteHot");
    assertEquals(
        set("b:2"),
        MultiPeerFollower.governorTrim(desired, decision),
        "the governor-demoted desired peer is trimmed; the rest are kept");
  }

  @Test
  void governorTrimIsANoOpWithoutADemoteHot() {
    Set<String> desired = set("a:1", "b:2", "c:3");
    // empty decision (OFF / a swallowed failure) → unchanged
    assertEquals(desired, MultiPeerFollower.governorTrim(desired, Optional.empty()));
    // a non-DemoteHot action (here RequestPeerShare, since known < target) → unchanged: in the flat
    // connect-all model only the over-active DemoteHot trims the live set.
    Optional<ShadowGovernor.Decision> notDemote =
        MultiPeerFollower.shadowDecision(
            PeerGovernorMode.FLAG,
            desired,
            desired,
            Set.of(),
            Map.of("a:1", 1L, "b:2", 1L, "c:3", 1L),
            Map.of(),
            rtt(Map.of()));
    assertFalse(
        notDemote.isPresent()
            && notDemote.get().action().orElse(null) instanceof PeerSelectionAction.DemoteHot,
        "this scenario does not produce a DemoteHot");
    assertEquals(desired, MultiPeerFollower.governorTrim(desired, notDemote));
  }

  @Test
  void shadowFlagAndEnforceComputeButOffStaysEmpty() {
    // The shadowDecision gate (#59): SHADOW/FLAG/ENFORCE all compute; OFF alone short-circuits.
    Set<String> desired = set("a:1");
    Set<String> connected = set("a:1", "b:2", "c:3"); // over target ⇒ a real action
    Map<String, Long> tips = Map.of("a:1", 100L, "b:2", 100L, "c:3", 90L);
    for (PeerGovernorMode m :
        List.of(PeerGovernorMode.SHADOW, PeerGovernorMode.FLAG, PeerGovernorMode.ENFORCE)) {
      assertTrue(
          MultiPeerFollower.shadowDecision(
                  m, desired, connected, Set.of(), tips, Map.of(), rtt(Map.of()))
              .isPresent(),
          m + " computes a decision");
    }
    assertTrue(
        MultiPeerFollower.shadowDecision(
                PeerGovernorMode.OFF, desired, connected, Set.of(), tips, Map.of(), rtt(Map.of()))
            .isEmpty(),
        "OFF stays empty");
  }

  // --- #64: the FED real metric (MutablePeerMetrics) drives the decision, not the proxy ---

  @Test
  void theMutablePeerMetricsQualityDrivesTheGovernorsDecision() {
    // The metric overload ranks by MutablePeerMetrics directly (not the freshness/RTT/recency
    // proxy). b:2 just failed (worst quality); a:1 and c:3 each recently served. desired={a,b}
    // (active target 2), connected={a,b,c} (3 > 2) ⇒ the over-active DemoteHot must shed the
    // metric-worst peer b:2 — note the tip map is empty, so a freshness proxy could NOT single out
    // b:2; only the real metric does. Keyed by ShadowGovernor.addressFor (the same
    // content-addressed
    // identity the follow loop's hooks use), so the metric resolves against the governor's
    // addresses.
    MutablePeerMetrics metrics = new MutablePeerMetrics();
    metrics.markServed(ShadowGovernor.addressFor("a:1"));
    metrics.markServed(ShadowGovernor.addressFor("c:3"));
    metrics.recordFailure(ShadowGovernor.addressFor("b:2"));

    Optional<ShadowGovernor.Decision> decision =
        MultiPeerFollower.shadowDecision(
            PeerGovernorMode.FLAG,
            set("a:1", "b:2"),
            set("a:1", "b:2", "c:3"),
            Set.of(),
            Map.of(), // no tips: the proxy would be freshness-blind here — only the metric ranks
            Map.of(),
            rtt(Map.of()),
            metrics);
    assertTrue(
        decision.isPresent()
            && decision.get().action().get() instanceof PeerSelectionAction.DemoteHot,
        "the metric overload computes a DemoteHot");
    assertEquals(
        set("b:2"),
        decision.get().actionPeers(),
        "the failing peer (worst by MutablePeerMetrics) is shed");
  }

  @Test
  void theMetricOverloadOffModeStillStaysEmpty() {
    // OFF short-circuits on the metric overload too — no compute regardless of the metric.
    MutablePeerMetrics metrics = new MutablePeerMetrics();
    assertTrue(
        MultiPeerFollower.shadowDecision(
                PeerGovernorMode.OFF,
                set("a:1"),
                set("a:1", "b:2", "c:3"),
                Set.of(),
                Map.of(),
                Map.of(),
                rtt(Map.of()),
                metrics)
            .isEmpty(),
        "OFF stays empty on the metric overload");
  }

  // --- #59: big-ledger backbone trim-protection (the governor never demotes a protected root) ---

  @Test
  void governorNeverShedsAProtectedBigLedgerPeerEvenWhenWorst() {
    // a:1 is the worst by freshness (tip 90 vs 100) AND a protected big-ledger backbone peer (in
    // the
    // governor's localRoots). The over-active DemoteHot (active 3 > target 2) must skip a:1 and
    // shed
    // a non-protected peer instead — so the backbone survives the FLAG/ENFORCE trim. Contrast
    // governorTrimDropsADesiredPeerTheGovernorWouldDemote (same tips, empty roots) where a:1 IS
    // shed.
    Map<String, Long> tips = new LinkedHashMap<>();
    tips.put("a:1", 90L); // worst by freshness
    tips.put("b:2", 100L);
    tips.put("c:3", 100L);
    Set<String> desired = set("a:1", "b:2");
    Optional<ShadowGovernor.Decision> decision =
        MultiPeerFollower.shadowDecision(
            PeerGovernorMode.FLAG,
            desired,
            set("a:1", "b:2", "c:3"),
            set("a:1"), // a:1 is a protected big-ledger root
            tips,
            Map.of(),
            rtt(Map.of()));
    assertTrue(
        decision.isPresent()
            && decision.get().action().get() instanceof PeerSelectionAction.DemoteHot,
        "the over-active trim still fires");
    assertFalse(
        decision.get().actionPeers().contains("a:1"),
        "the protected big-ledger peer is never in the demotion set");
    assertTrue(
        MultiPeerFollower.governorTrim(desired, decision).contains("a:1"),
        "the protected big-ledger peer survives the trim despite ranking worst");
  }

  @Test
  void protectedRootsUnionsConfiguredRootsAndBigLedger() {
    assertEquals(
        set("r1:1", "r2:2", "big1:1", "big2:2"),
        MultiPeerFollower.protectedRoots(set("r1:1", "r2:2"), set("big1:1", "big2:2")),
        "the protected set is the configured roots ∪ the big-ledger backbone");
    assertEquals(
        set("r1:1"),
        MultiPeerFollower.protectedRoots(set("r1:1"), Set.of()),
        "an empty big-ledger view leaves the configured roots untouched");
  }
}
