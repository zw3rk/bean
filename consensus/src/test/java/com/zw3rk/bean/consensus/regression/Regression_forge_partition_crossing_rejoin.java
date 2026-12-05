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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.consensus.SelectView;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Forge-on-partition guard (a) — the low-density-Leios <b>crossing rejoin</b>.
 *
 * <p>The 2026-11-26 darwin-2 outage (02:54–04:01Z: 11 forges on an un-anchored tip, 7 orphaned) and
 * the 2026-07-21 512-block fork share one adopt-side hole: a node that skated ahead on a private
 * fork never rejoins <em>at the crossing</em> — the moment the network's competing branch reaches
 * our height. On low-density Leios (70–180 s block gaps) the crossing sibling is routinely more
 * than the Conway {@code RestrictedVRFTiebreaker 5} window away, so the #175 window gate deems it
 * "incomparable — keep ours" and the node skates past into ahead-again, where every gate fails
 * open.
 *
 * <p>The fix widens the equal-height rejoin to the <b>VRF union</b> ({@link
 * ChainOrder#preferCandidateUnion}), i.e. the unrestricted (pre-Conway) VRF order. Upstream selects
 * the tiebreaker flavour by era, so no Conway/Dijkstra-era upstream node makes the out-of-window
 * switch; this is bean-only policy, justified by #171 (an own tip no peer mirrors is a guaranteed
 * orphan) and staged OFF/MONITOR/ENFORCE (default OFF). Where the unrestricted order keeps ours
 * (our VRF wins or ties, a shorter chain) the node still keeps ours, so #175's churn fix is
 * preserved byte-for-byte.
 *
 * <p>Scope: the abandon path only (the no-relay multi-peer producer). The strict follower path and
 * the forge-side VRF gate ({@code ForgeSyncGate}, pinned byte-exact by {@code Regression_143})
 * are untouched.
 */
final class Regression_forge_partition_crossing_rejoin {

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static SelectView tip(long blockNo, long slot, int issuer, int vrf) {
    return new SelectView(blockNo, slot, fill(28, issuer), 0, fill(64, vrf));
  }

  private final ChainOrder order = ChainOrder.conway();
  // The no-relay (--abandon-equal-height-fork) multi-peer PRODUCER (the live leios wiring).
  private final MultiPeerSelection producer =
      new MultiPeerSelection(ChainOrder.conway(), /* abandonOwnForkAtEqualHeight= */ true);

  // ── the union ──────────────────────────────────────────────────────────────

  @Test
  void unionAgreesWithBothRevisionsWhereTheyAgree() {
    SelectView ours = tip(100, 100, 0xA0, 0x40);
    // Longer candidate: both revisions switch.
    assertTrue(
        order.preferCandidateUnion(ours, tip(101, 200, 0xB0, 0xFF)),
        "a longer chain wins under either revision");
    // Shorter candidate: neither switches.
    assertFalse(
        order.preferCandidateUnion(ours, tip(99, 50, 0xB0, 0x01)),
        "a shorter chain loses under either revision");
    // Equal height, our VRF wins: neither switches.
    assertFalse(
        order.preferCandidateUnion(ours, tip(100, 150, 0xB0, 0x80)),
        "our smaller VRF keeps ours under either revision");
    // Equal height, tied VRF: neither switches (first-seen wins).
    assertFalse(
        order.preferCandidateUnion(ours, tip(100, 150, 0xB0, 0x40)),
        "a tied VRF keeps ours under either revision");
  }

  @Test
  void unionAcceptsWhatEitherRevisionAccepts() {
    SelectView ours = tip(100, 100, 0xA0, 0x80);
    // In-window, candidate VRF smaller: both revisions switch.
    assertTrue(
        order.preferCandidateUnion(ours, tip(100, 103, 0xB0, 0x10)),
        "in-window VRF loss switches under both revisions");
    // THE WIDENING: 42 slots apart (the #175 trace distance), candidate VRF smaller — Conway
    // abstains ("incomparable"), pre-Conway switches. The union switches.
    assertTrue(
        order.preferCandidate(ours, tip(100, 142, 0xB0, 0x10)) == false
            && order.preferCandidateUnion(ours, tip(100, 142, 0xB0, 0x10)),
        "out-of-window VRF loss: Conway keeps, the union accepts (pre-Conway switches)");
    // Out-of-window, candidate VRF LARGER: neither revision switches — still keep ours (#175).
    assertFalse(
        order.preferCandidateUnion(tip(100, 100, 0xA0, 0x10), tip(100, 142, 0xB0, 0x90)),
        "out-of-window VRF win: neither revision switches — keep ours");
  }

  // ── the crossing rejoin ────────────────────────────────────────────────────

  @Test
  void crossingRejoinAbandonsThePrivateForkToTheOutOfWindowNetworkBranch() {
    // The d2 shape: our tip is block 150341 @ slot 3381004 (our own forge, VRF loses); the
    // network's competing branch reached the same height 120 slots later (a low-density gap, far
    // outside the 5-slot window) with the smaller VRF. Pre-fix bestPeer keeps ours (incomparable)
    // and we skate past; the fix rejoins at the crossing.
    SelectView ourForge = tip(150_341L, 3_381_004L, 0xBE, 0x80);
    Map<String, SelectView> peers = Map.of("net", tip(150_341L, 3_381_124L, 0x77, 0x10));
    assertEquals(
        Optional.of("net"),
        producer.bestPeer(ourForge, peers),
        "a private fork rejoins the network branch at the crossing when the union prefers it");
  }

  @Test
  void crossingRejoinPicksTheUnrestrictedMinimumDeterministically() {
    // Two out-of-window competitors: the rejoin target is the unrestricted minimum, independent
    // of peer iteration order (the E41 sorted-fold discipline, extended past the window).
    SelectView ourForge = tip(150_341L, 3_381_004L, 0xBE, 0x80);
    Map<String, SelectView> ab = new LinkedHashMap<>();
    ab.put("a-peer", tip(150_341L, 3_381_100L, 0x77, 0x30));
    ab.put("z-peer", tip(150_341L, 3_381_120L, 0x78, 0x10));
    Map<String, SelectView> ba = new LinkedHashMap<>();
    ba.put("z-peer", tip(150_341L, 3_381_120L, 0x78, 0x10));
    ba.put("a-peer", tip(150_341L, 3_381_100L, 0x77, 0x30));
    assertEquals(Optional.of("z-peer"), producer.bestPeer(ourForge, ab));
    assertEquals(
        Optional.of("z-peer"),
        producer.bestPeer(ourForge, ba),
        "the crossing rejoin target is iteration-order independent");
  }

  @Test
  void crossingRejoinKeepsOursWhenOurVrfWins_the175Trace() {
    // The exact #175 anti-churn pin: our own forge @ 3239458 (VRF 0x10, smaller) vs the peer's
    // equal-height block 42 slots later (VRF 0x90). Neither revision switches — keep ours, let
    // clause-1 longest-chain converge by length.
    SelectView ourForge = tip(134_398L, 3_239_458L, 0xBE, 0x10);
    assertTrue(
        producer.bestPeer(ourForge, Map.of("later", tip(134_398L, 3_239_500L, 0x77, 0x90)))
            .isEmpty(),
        "our VRF wins out-of-window — keep ours (#175, no churn)");
  }

  @Test
  void crossingRejoinKeepsOursOnATiedVrf() {
    SelectView ourForge = tip(134_398L, 3_239_458L, 0xBE, 0x40);
    assertTrue(
        producer.bestPeer(ourForge, Map.of("tied", tip(134_398L, 3_239_500L, 0xB0, 0x40)))
            .isEmpty(),
        "a tied VRF keeps ours — first-seen wins under either revision");
  }

  @Test
  void crossingRejoinNeverSurrendersADiffusingBlock() {
    // A peer holds OUR OWN block 150341 (a mirror: it is diffusing and may still land) while a
    // second peer offers an out-of-window smaller-VRF competitor. Our fork is not provably
    // private, so the crossing rejoin does not fire — converge by length instead.
    SelectView ourForge = tip(150_341L, 3_381_004L, 0xBE, 0x80);
    Map<String, SelectView> peers = new LinkedHashMap<>();
    peers.put("mirror", tip(150_341L, 3_381_004L, 0xBE, 0x80));
    peers.put("net", tip(150_341L, 3_381_124L, 0x77, 0x10));
    assertTrue(
        producer.bestPeer(ourForge, peers).isEmpty(),
        "a diffusing block (peer mirror) is never surrendered to the crossing rejoin");
  }

  @Test
  void crossingRejoinNeverAdoptsAShorterChain() {
    SelectView ourForge = tip(150_341L, 3_381_004L, 0xBE, 0x80);
    assertTrue(
        producer.bestPeer(ourForge, Map.of("behind", tip(150_340L, 3_380_900L, 0x77, 0x01)))
            .isEmpty(),
        "a strictly shorter chain is never adopted — our newest block may yet land");
  }

  @Test
  void inWindowAbandonIsUnchanged() {
    // The #171/#175 in-window behaviour is byte-identical: an in-window competitor still triggers
    // the blunt abandon even when our VRF wins it (pinned by Regression_175 + Regression_171b).
    SelectView ourForge = tip(4_410_509L, 115_555_946L, 0xBE, 0x11);
    assertEquals(
        Optional.of("near"),
        producer.bestPeer(ourForge, Map.of("near", tip(4_410_509L, 115_555_949L, 0x77, 0x90))),
        "in-window abandon unchanged");
  }

  // ── F2: OFF/MONITOR/ENFORCE staging ────────────────────────────────────────

  @Test
  void offSkipsTheCrossingRejoin() {
    // The 2c-eligible shape (out-of-window smaller-VRF competitor, no mirror): OFF keeps ours —
    // byte-identical to the pre-2c abandon path — while ENFORCE rejoins.
    SelectView ourForge = tip(150_341L, 3_381_004L, 0xBE, 0x80);
    Map<String, SelectView> peers = Map.of("net", tip(150_341L, 3_381_124L, 0x77, 0x10));
    assertTrue(
        producer
            .bestPeer(ourForge, peers, MultiPeerSelection.CrossingRejoinMode.OFF, null)
            .isEmpty(),
        "OFF never rejoins at the crossing");
    assertEquals(
        Optional.of("net"),
        producer.bestPeer(ourForge, peers, MultiPeerSelection.CrossingRejoinMode.ENFORCE, null),
        "ENFORCE rejoins at the crossing");
  }

  @Test
  void monitorReportsTheWouldBeRejoinWithoutActing() {
    // MONITOR evaluates the identical pick, hands it to the sink, and still keeps ours.
    SelectView ourForge = tip(150_341L, 3_381_004L, 0xBE, 0x80);
    Map<String, SelectView> peers = Map.of("net", tip(150_341L, 3_381_124L, 0x77, 0x10));
    List<MultiPeerSelection.CrossingRejoinDecision> reported = new ArrayList<>();
    assertTrue(
        producer
            .bestPeer(
                ourForge, peers, MultiPeerSelection.CrossingRejoinMode.MONITOR, reported::add)
            .isEmpty(),
        "MONITOR never acts on the crossing rejoin");
    assertEquals(1, reported.size(), "MONITOR reports exactly the would-be rejoin");
    assertEquals("net", reported.get(0).peer(), "the reported target is the 2c pick");
    assertEquals(
        150_341L, reported.get(0).candidate().blockNo(), "the reported height is the crossing");
  }

  @Test
  void monitorSilentWhenNothingToRejoinTo() {
    // No crossing (our VRF wins): MONITOR evaluates silently — no report, no adopt.
    SelectView ourForge = tip(134_398L, 3_239_458L, 0xBE, 0x10);
    Map<String, SelectView> peers = Map.of("later", tip(134_398L, 3_239_500L, 0x77, 0x90));
    List<MultiPeerSelection.CrossingRejoinDecision> reported = new ArrayList<>();
    assertTrue(
        producer
            .bestPeer(
                ourForge, peers, MultiPeerSelection.CrossingRejoinMode.MONITOR, reported::add)
            .isEmpty());
    assertTrue(reported.isEmpty(), "no crossing ⇒ nothing to report");
  }

  @Test
  void crossingRejoinModeParseGrammar() {
    assertEquals(
        MultiPeerSelection.CrossingRejoinMode.OFF,
        MultiPeerSelection.CrossingRejoinMode.parse(null),
        "unset ⇒ OFF");
    assertEquals(
        MultiPeerSelection.CrossingRejoinMode.OFF,
        MultiPeerSelection.CrossingRejoinMode.parse("  "),
        "blank ⇒ OFF");
    assertEquals(
        MultiPeerSelection.CrossingRejoinMode.OFF,
        MultiPeerSelection.CrossingRejoinMode.parse("bogus"),
        "unknown ⇒ OFF (never changes adoption on a typo)");
    assertEquals(
        MultiPeerSelection.CrossingRejoinMode.MONITOR,
        MultiPeerSelection.CrossingRejoinMode.parse("monitor"),
        "monitor");
    assertEquals(
        MultiPeerSelection.CrossingRejoinMode.ENFORCE,
        MultiPeerSelection.CrossingRejoinMode.parse("enforce"),
        "enforce");
    assertEquals(
        MultiPeerSelection.CrossingRejoinMode.ENFORCE,
        MultiPeerSelection.CrossingRejoinMode.parse("true"),
        "legacy boolean grammar: true ⇒ ENFORCE");
    assertEquals(
        MultiPeerSelection.CrossingRejoinMode.OFF,
        MultiPeerSelection.CrossingRejoinMode.parse("false"),
        "legacy boolean grammar: false ⇒ OFF");
  }

  // ── F4: the diffusion grace ────────────────────────────────────────────────

  @Test
  void crossingRejoinNeverTakesAStaleSiblingOverAFresherForge() {
    // F4: the network sibling is out-of-window with a smaller VRF (the union prefers it) but
    // OLDER than our just-forged tip — our block had no diffusion chance yet, so surrendering it
    // would orphan a block that was still landing. ENFORCE still keeps ours.
    SelectView ourForge = tip(150_341L, 3_381_124L, 0xBE, 0x80);
    Map<String, SelectView> peers = Map.of("stale", tip(150_341L, 3_381_004L, 0x77, 0x10));
    assertTrue(
        order.preferCandidateUnion(ourForge, peers.get("stale")),
        "fixture check: the union prefers the stale smaller-VRF sibling");
    assertTrue(
        producer.bestPeer(ourForge, peers).isEmpty(),
        "a stale out-of-window sibling must not take a fresher own forge");
    assertTrue(
        producer.crossingRejoinCandidate(ourForge, peers).isEmpty(),
        "the grace blocks the pick itself, not just the fold");
  }

  @Test
  void crossingRejoinCandidateIsNullSafe() {
    SelectView ourForge = tip(150_341L, 3_381_004L, 0xBE, 0x80);
    assertTrue(producer.crossingRejoinCandidate(null, Map.of()).isEmpty());
    assertTrue(producer.crossingRejoinCandidate(ourForge, null).isEmpty());
  }
}
