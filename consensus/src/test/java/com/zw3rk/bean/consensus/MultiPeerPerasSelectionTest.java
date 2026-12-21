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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.peras.AnchoredFragmentView;
import com.zw3rk.bean.consensus.peras.FragmentPoint;
import com.zw3rk.bean.consensus.peras.PerasWeightSnapshot;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Wave P2: {@link MultiPeerSelection#bestPeerWeighted} — out-of-band cert wakeup re-evaluation
 * (fingerprint bump, no new ChainSync messages, adopts the previously rejected shorter fork),
 * producer-policy gating ({@code abandonOwnForkAtEqualHeight} / crossing / stale re-anchor never
 * override a heavier boosted fork), and empty-snapshot delegation to legacy.
 */
final class MultiPeerPerasSelectionTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] hashOf(long seed) {
    byte[] h = new byte[32];
    long v = seed * 0x9E3779B97F4A7C15L + 7;
    for (int i = 0; i < 32; i++) {
      v = v * 6364136223846793005L + 1442695040888963407L;
      h[i] = (byte) (v >>> 33);
    }
    return h;
  }

  private static FragmentPoint pt(long slot, long blockNo, long seed) {
    return new FragmentPoint(slot, hashOf(seed), blockNo);
  }

  private static AnchoredFragmentView frag(
      FragmentPoint anchor, java.util.List<FragmentPoint> pts, int issuer, int vrf) {
    var tip = pts.get(pts.size() - 1);
    return AnchoredFragmentView.anchoredAt(
        anchor,
        pts,
        new SelectView(tip.blockNo(), tip.slot(), filled(28, issuer), 0, filled(64, vrf)));
  }

  private static final FragmentPoint ANCHOR = pt(100, 100, 1);

  @Test
  void certArrivalWakesReevaluationAndAdoptsShorterBoostedFork() {
    // Peer A holds a SHORTER competing fragment (2 blocks vs our 5). Initially rejected.
    var oursPts =
        java.util.List.of(
            pt(101, 101, 11),
            pt(102, 102, 12),
            pt(103, 103, 13),
            pt(104, 104, 14),
            pt(105, 105, 15));
    var candPts = java.util.List.of(pt(101, 101, 21), pt(102, 102, 22));
    AnchoredFragmentView ours = frag(ANCHOR, oursPts, 0xA0, 0x10);
    AnchoredFragmentView cand = frag(ANCHOR, candPts, 0xB0, 0xFF);
    Map<String, AnchoredFragmentView> candidates = Map.of("peerA", cand);

    AtomicReference<PerasWeightSnapshot> live = new AtomicReference<>(PerasWeightSnapshot.EMPTY);
    MultiPeerSelection selection = new MultiPeerSelection(ChainOrder.conway(), false, live::get);
    assertTrue(
        selection.bestPeerWeighted(ours, candidates, 2160).isEmpty(),
        "pre-cert: shorter unboosted candidate is rejected (legacy length rule)");

    // Out-of-band cert arrives: NO new ChainSync messages, only the snapshot fingerprint bumps.
    // The follower's wakeup re-runs this same re-evaluation (see onPerasWeightSnapshotChanged).
    long before = live.get().fingerprint();
    live.set(PerasWeightSnapshot.EMPTY.add(candPts.get(1).slot(), candPts.get(1).hash(), 10L));
    assertTrue(live.get().fingerprint() != before, "cert bump changes the fingerprint");
    assertEquals(
        Optional.of("peerA"),
        selection.bestPeerWeighted(ours, candidates, 2160),
        "post-cert re-evaluation adopts the now-heavier shorter fork (2 + 10 > 5)");
  }

  @Test
  void abandonPolicyCannotOverrideHeavierBoostedOurChain() {
    // Producer abandon ON. Ours boosted heavier at EQUAL height; candidate equal height lighter.
    FragmentPoint oursTipPt = pt(105, 105, 15);
    var oursPts =
        java.util.List.of(
            pt(101, 101, 11), pt(102, 102, 12), pt(103, 103, 13), pt(104, 104, 14), oursTipPt);
    var candPts =
        java.util.List.of(
            pt(101, 101, 21),
            pt(102, 102, 22),
            pt(103, 103, 23),
            pt(104, 104, 24),
            pt(106, 105, 25));
    AnchoredFragmentView ours = frag(ANCHOR, oursPts, 0xA0, 0x80);
    AnchoredFragmentView cand = frag(ANCHOR, candPts, 0xB0, 0x90);
    PerasWeightSnapshot snap =
        PerasWeightSnapshot.EMPTY.add(oursTipPt.slot(), oursTipPt.hash(), 10L);
    MultiPeerSelection producer = new MultiPeerSelection(ChainOrder.conway(), true, () -> snap);
    assertTrue(
        producer.bestPeerWeighted(ours, Map.of("peerA", cand), 2160).isEmpty(),
        "abandon must not drop our heavier boosted tip for a lighter equal-height sibling");
    // Legacy (empty snapshot) DOES abandon here (in-window equal-height different block) —
    // proving the gate, not the fixture, keeps ours.
    MultiPeerSelection legacyProducer = new MultiPeerSelection(ChainOrder.conway(), true);
    assertEquals(
        Optional.of("peerA"),
        legacyProducer.bestPeer(
            ours.tipView().orElseThrow(), Map.of("peerA", cand.tipView().orElseThrow())),
        "legacy abandon fires at equal height (control)");
  }

  @Test
  void crossingRejoinCannotOverrideHeavierBoostedOurChain() {
    // Equal height, out-of-window slot (dist > 5), candidate has smaller VRF (crossing would
    // fire in ENFORCE legacy) — but ours is boosted heavier, so weighted keeps ours.
    var oursPts = java.util.List.of(pt(101, 101, 31), pt(102, 102, 32));
    var candPts = java.util.List.of(pt(110, 101, 41), pt(111, 102, 42));
    FragmentPoint oursTipPt = oursPts.get(1);
    AnchoredFragmentView ours = frag(ANCHOR, oursPts, 0xA0, 0x80);
    AnchoredFragmentView cand = frag(ANCHOR, candPts, 0xB0, 0x01); // smaller VRF, later slot
    PerasWeightSnapshot snap =
        PerasWeightSnapshot.EMPTY.add(oursTipPt.slot(), oursTipPt.hash(), 5L);
    MultiPeerSelection producer = new MultiPeerSelection(ChainOrder.conway(), true, () -> snap);
    assertTrue(
        producer
            .bestPeerWeighted(
                ours,
                Map.of("peerA", cand),
                2160,
                MultiPeerSelection.CrossingRejoinMode.ENFORCE,
                null)
            .isEmpty(),
        "crossing rejoin must not override a heavier boosted fork");
  }

  @Test
  void weightedStaleReanchorTargetsShorterHeavierAndRefusesLighter() {
    // Ours strictly higher by blockNo (private fork), stale by wall-clock + drought, candidate
    // shorter but heavier with a fresher slot: weighted re-anchor fires where legacy clause (a)
    // by raw blockNo would also fire (higher ours) — the decisive cases are the weight gates:
    // Make ours a 10-block suffix for a clean private-fork height gap.
    java.util.List<FragmentPoint> oursChain = new java.util.ArrayList<>();
    for (int i = 1; i <= 10; i++) {
      oursChain.add(pt(190 + i, 100 + i, 60L + i));
    }
    FragmentPoint candTip = pt(500, 103, 71);
    var candPts = java.util.List.of(pt(498, 101, 72), pt(499, 102, 73), candTip);
    AnchoredFragmentView ours = frag(ANCHOR, oursChain, 0xA0, 0x10);
    AnchoredFragmentView cand = frag(ANCHOR, candPts, 0xB0, 0xFF);
    long wallClock = 1000;
    long maxBehind = 100;
    long drought = 60_000;
    long droughtWindow = 10_000;

    // Candidate heavier (boost 20): re-anchor onto it despite shorter height.
    PerasWeightSnapshot heavySnap =
        PerasWeightSnapshot.EMPTY.add(candTip.slot(), candTip.hash(), 20L);
    MultiPeerSelection heavy = new MultiPeerSelection(ChainOrder.conway(), true, () -> heavySnap);
    var decision =
        heavy.staleForkReanchorWeighted(
            ours, Map.of("peerA", cand), wallClock, maxBehind, drought, droughtWindow);
    assertTrue(decision.isPresent(), "shorter-but-heavier fresher candidate re-anchors");
    assertEquals("peerA", decision.orElseThrow().peer());

    // Ours heavier (boosted): never re-anchor onto the lighter candidate.
    FragmentPoint ourTipPt = oursChain.get(oursChain.size() - 1);
    PerasWeightSnapshot ourHeavy =
        PerasWeightSnapshot.EMPTY.add(ourTipPt.slot(), ourTipPt.hash(), 20L);
    MultiPeerSelection oursHeavySel =
        new MultiPeerSelection(ChainOrder.conway(), true, () -> ourHeavy);
    assertTrue(
        oursHeavySel
            .staleForkReanchorWeighted(
                ours, Map.of("peerA", cand), wallClock, maxBehind, drought, droughtWindow)
            .isEmpty(),
        "lighter candidate never re-anchors us off a heavier boosted fork");
  }

  @Test
  void emptySnapshotDelegatesToLegacyBestPeerExactly() {
    var oursPts = java.util.List.of(pt(101, 101, 81), pt(102, 102, 82));
    var candPts = java.util.List.of(pt(101, 101, 91), pt(102, 102, 92), pt(103, 103, 93));
    AnchoredFragmentView ours = frag(ANCHOR, oursPts, 0xA0, 0x10);
    AnchoredFragmentView cand = frag(ANCHOR, candPts, 0xB0, 0xFF);
    MultiPeerSelection selection =
        new MultiPeerSelection(ChainOrder.conway(), false, () -> PerasWeightSnapshot.EMPTY);
    assertEquals(
        selection.bestPeer(
            ours.tipView().orElseThrow(), Map.of("peerA", cand.tipView().orElseThrow())),
        selection.bestPeerWeighted(ours, Map.of("peerA", cand), 2160),
        "EMPTY snapshot: weighted entry point is byte-identical to legacy bestPeer");
    assertEquals(
        Optional.of("peerA"), selection.bestPeerWeighted(ours, Map.of("peerA", cand), 2160));
  }

  @Test
  void weightedWinnerOutranksLongerUnboostedPeer() {
    var oursPts = java.util.List.of(pt(101, 101, 111));
    var longPts =
        java.util.List.of(
            pt(101, 101, 121), pt(102, 102, 122), pt(103, 103, 123), pt(104, 104, 124));
    var boostedPts = java.util.List.of(pt(101, 101, 131));
    FragmentPoint boostedTip = boostedPts.get(0);
    AnchoredFragmentView ours = frag(ANCHOR, oursPts, 0xA0, 0x10);
    PerasWeightSnapshot snap =
        PerasWeightSnapshot.EMPTY.add(boostedTip.slot(), boostedTip.hash(), 10L);
    MultiPeerSelection selection = new MultiPeerSelection(ChainOrder.conway(), false, () -> snap);
    Map<String, AnchoredFragmentView> candidates =
        Map.of(
            "longPeer",
            frag(ANCHOR, longPts, 0xB0, 0x20),
            "boostedPeer",
            frag(ANCHOR, boostedPts, 0xC0, 0xFF));
    assertEquals(
        Optional.of("boostedPeer"),
        selection.bestPeerWeighted(ours, candidates, 2160),
        "1 + boost 10 = 11 beats the longer unboosted 4-block fork");
  }

  @Test
  void pureFollowerRefusesForkDeeperThanKEvenWhenHeavier() {
    // CRITICAL-2/CON-22: k=2, ours suffix 3 (=k+1), candidate forks at the anchor with 4 boosted
    // blocks. Legacy raw-blockNo would adopt it; weighted must refuse on BOTH policies.
    FragmentPoint anchor = pt(100, 100, 501);
    var oursPts = java.util.List.of(pt(101, 101, 511), pt(102, 102, 512), pt(103, 103, 513));
    var candPts =
        java.util.List.of(
            pt(101, 101, 521), pt(102, 102, 522), pt(103, 103, 523), pt(104, 104, 524));
    FragmentPoint candTip = candPts.get(candPts.size() - 1);
    AnchoredFragmentView ours = frag(anchor, oursPts, 0xA0, 0x10);
    AnchoredFragmentView cand = frag(anchor, candPts, 0xB0, 0xFF);
    PerasWeightSnapshot snap =
        PerasWeightSnapshot.EMPTY.add(candTip.slot(), candTip.hash(), 1_000L);
    MultiPeerSelection follower = new MultiPeerSelection(ChainOrder.conway(), false, () -> snap);
    assertTrue(
        follower.bestPeerWeighted(ours, Map.of("peerA", cand), 2).isEmpty(),
        "pure follower: >k fork refused despite shorter+heavier");
    MultiPeerSelection producer = new MultiPeerSelection(ChainOrder.conway(), true, () -> snap);
    assertTrue(
        producer.bestPeerWeighted(ours, Map.of("peerA", cand), 2).isEmpty(),
        "producer: abandon/crossing never resurrect a >k fork");
  }

  @Test
  void pureFollowerEqualWeightKeepsOursOnWorseVrfCandidate() {
    // CRITICAL-2: equal total weight (ours 104+1, cand 105+0), cand worse VRF in-window.
    // Legacy raw-blockNo (105 > 104) would switch; weighted pure follower must keep ours.
    FragmentPoint anchor = pt(100, 100, 601);
    var oursPts =
        java.util.List.of(
            pt(197, 101, 611), pt(198, 102, 612), pt(199, 103, 613), pt(200, 104, 614));
    var candPts =
        java.util.List.of(
            pt(197, 101, 621),
            pt(198, 102, 622),
            pt(199, 103, 623),
            pt(200, 104, 624),
            pt(201, 105, 625));
    FragmentPoint oursTip = oursPts.get(oursPts.size() - 1);
    AnchoredFragmentView ours = frag(anchor, oursPts, 0xA0, 0x10);
    AnchoredFragmentView cand = frag(anchor, candPts, 0xB0, 0xFF);
    PerasWeightSnapshot snap = PerasWeightSnapshot.EMPTY.add(oursTip.slot(), oursTip.hash(), 1L);
    MultiPeerSelection follower = new MultiPeerSelection(ChainOrder.conway(), false, () -> snap);
    assertTrue(
        follower.bestPeerWeighted(ours, Map.of("peerA", cand), 2160).isEmpty(),
        "equal weight + worse VRF: pure follower keeps ours (no legacy fallback)");
  }

  @Test
  void producerEqualWeightAbandonFiresOverNormalizedPair() {
    // CRITICAL-2 phase 2b: same equal-weight fixture on the producer path — the in-window
    // equal-weight competing branch IS abandoned to, directly over the normalized pair.
    FragmentPoint anchor = pt(100, 100, 701);
    var oursPts =
        java.util.List.of(
            pt(197, 101, 711), pt(198, 102, 712), pt(199, 103, 713), pt(200, 104, 714));
    var candPts =
        java.util.List.of(
            pt(197, 101, 721),
            pt(198, 102, 722),
            pt(199, 103, 723),
            pt(200, 104, 724),
            pt(201, 105, 725));
    FragmentPoint oursTip = oursPts.get(oursPts.size() - 1);
    AnchoredFragmentView ours = frag(anchor, oursPts, 0xA0, 0x10);
    AnchoredFragmentView cand = frag(anchor, candPts, 0xB0, 0xFF);
    PerasWeightSnapshot snap = PerasWeightSnapshot.EMPTY.add(oursTip.slot(), oursTip.hash(), 1L);
    MultiPeerSelection producer = new MultiPeerSelection(ChainOrder.conway(), true, () -> snap);
    assertEquals(
        Optional.of("peerA"),
        producer.bestPeerWeighted(ours, Map.of("peerA", cand), 2160),
        "producer equal-weight abandon fires (strictly equal normalized totals, within k)");
  }

  @Test
  void staleForkWeightedRespectsKAndUnboostedEscape() {
    // MEDIUM-2: (i) >k candidate refused by the k overload; (ii) unboosted stale fork escapes
    // to a fresher LIGHTER network chain when an unrelated boost makes the snapshot non-empty.
    FragmentPoint anchor = pt(100, 100, 801);
    var oursPts = java.util.List.of(pt(205, 105, 811), pt(210, 110, 812));
    var candPts = java.util.List.of(pt(498, 101, 821), pt(500, 103, 822));
    AnchoredFragmentView ours = frag(anchor, oursPts, 0xA0, 0x10);
    AnchoredFragmentView cand = frag(anchor, candPts, 0xB0, 0xFF);
    // Unrelated boost on the anchor point: snapshot non-empty, both suffix boosts zero.
    PerasWeightSnapshot snap = PerasWeightSnapshot.EMPTY.add(anchor.slot(), anchor.hash(), 3L);
    MultiPeerSelection sel = new MultiPeerSelection(ChainOrder.conway(), true, () -> snap);
    assertTrue(
        sel.staleForkReanchorWeighted(ours, Map.of("peerA", cand), 1000, 100, 60_000, 10_000, 2160)
            .isPresent(),
        "unboosted stale fork + fresher lighter candidate: legacy escape preserved");
    assertTrue(
        sel.staleForkReanchorWeighted(ours, Map.of("peerA", cand), 1000, 100, 60_000, 10_000, 1)
            .isEmpty(),
        "k=1: rollback of our 2-block suffix refused (CON-22)");
  }

  @Test
  void mirrorInAbandonRacePreventsEqualWeightFlipFlop() {
    // BLOCKER-2: no-relay producer (abandon ON, non-empty snapshot). Peer 1 MIRRORS our tip
    // block (same point + issuer + VRF 0x10); Peer 2 holds an in-window equal-weight sibling
    // with a WORSE VRF (0xFF). Phase 2b must race BOTH: the mirror wins the unrestricted
    // fold, then the sameBlock gate suppresses the abandon — otherwise tick 1 abandons to
    // Peer 2 and tick 2 phase 1 flips back to the mirror, reorging every tick forever.
    FragmentPoint oursTipPt = pt(105, 105, 15);
    FragmentPoint otherTipPt = pt(106, 105, 25); // 1 slot away: inside the VRF window
    AnchoredFragmentView ours = frag(ANCHOR, java.util.List.of(oursTipPt), 0xA0, 0x10);
    AnchoredFragmentView mirror = frag(ANCHOR, java.util.List.of(oursTipPt), 0xA0, 0x10);
    AnchoredFragmentView other = frag(ANCHOR, java.util.List.of(otherTipPt), 0xB0, 0xFF);
    // Equal normalized totals (both tips boosted +5): neither phase-1 nor weight decides.
    PerasWeightSnapshot snap =
        PerasWeightSnapshot.EMPTY.add(oursTipPt.slot(), oursTipPt.hash(), 5L)
            .add(otherTipPt.slot(), otherTipPt.hash(), 5L);
    MultiPeerSelection producer = new MultiPeerSelection(ChainOrder.conway(), true, () -> snap);
    assertTrue(
        producer
            .bestPeerWeighted(
                ours, Map.of("peerMirror", mirror, "peerOther", other), 2160)
            .isEmpty(),
        "mirror wins the abandon race and suppresses it: no flip-flop to the worse-VRF sibling");
    // Control (proves the fixture arms the abandon): without the mirror, Peer 2 is abandoned to.
    assertEquals(
        Optional.of("peerOther"),
        producer.bestPeerWeighted(ours, Map.of("peerOther", other), 2160),
        "control: equal-weight in-window sibling abandoned to when no mirror holds our block");
  }
}
