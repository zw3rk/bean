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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.peras.AnchoredFragmentView;
import com.zw3rk.bean.consensus.peras.FragmentPoint;
import com.zw3rk.bean.consensus.peras.PerasChainOrder;
import com.zw3rk.bean.consensus.peras.PerasWeightSnapshot;
import com.zw3rk.bean.consensus.peras.WeightedSelectView;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Wave P2: {@link com.zw3rk.bean.consensus.peras.WeightedSelectView} + {@link
 * com.zw3rk.bean.consensus.peras.PerasChainOrder} — the empty-snapshot equivalence fuzz against
 * legacy {@link ChainOrder}, shorter-heavier wins, equal-weight Praos tiebreak, common-anchor
 * normalization (no double-counting across sliding anchors), and the strict length-based {@code
 * k} guard (CON-22: boost never extends the rollback window).
 */
final class WeightedSelectViewAndChainOrderTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] hashOf(long seed) {
    byte[] h = new byte[32];
    long v = seed * 0x9E3779B97F4A7C15L + 1;
    for (int i = 0; i < 32; i++) {
      v = v * 6364136223846793005L + 1442695040888963407L;
      h[i] = (byte) (v >>> 33);
    }
    return h;
  }

  private static SelectView view(FragmentPoint p, int issuerByte, int vrfByte) {
    return new SelectView(p.blockNo(), p.slot(), filled(28, issuerByte), 0, filled(64, vrfByte));
  }

  /** A fragment: shared anchor point + suffix points (blockNos assigned by the caller). */
  private static AnchoredFragmentView fragment(
      FragmentPoint anchor, List<FragmentPoint> suffix, int tipIssuer, int tipVrf) {
    if (suffix.isEmpty()) {
      return AnchoredFragmentView.emptyAt(Optional.of(anchor));
    }
    return AnchoredFragmentView.anchoredAt(
        anchor, suffix, view(suffix.get(suffix.size() - 1), tipIssuer, tipVrf));
  }

  private static FragmentPoint point(long slot, long blockNo, long seed) {
    return new FragmentPoint(slot, hashOf(seed), blockNo);
  }

  // ---- EMPTY snapshot ≡ legacy ChainOrder (property fuzz) ----

  @Test
  void emptySnapshotMatchesLegacyOrderAcrossRandomForks() {
    ChainOrder legacy = ChainOrder.conway();
    PerasChainOrder weighted = new PerasChainOrder(legacy);
    Random rnd = new Random(42L);
    for (int trial = 0; trial < 500; trial++) {
      long anchorBlockNo = 1000;
      FragmentPoint anchor = point(5000, anchorBlockNo, 1);
      int oursLen = 1 + rnd.nextInt(6);
      int candLen = 1 + rnd.nextInt(6);
      // Disjoint hash seeds per branch (real forks share only the anchor): overlapping seeds
      // would fabricate accidental mid-chain intersections the generators don't intend.
      List<FragmentPoint> oursPts = chainAfter(anchor, oursLen, 1_000_000L + trial * 100L, rnd);
      List<FragmentPoint> candPts = chainAfter(anchor, candLen, 2_000_000L + trial * 100L, rnd);
      AnchoredFragmentView ours =
          fragment(anchor, oursPts, rnd.nextInt(256), rnd.nextInt(256));
      AnchoredFragmentView cand =
          fragment(anchor, candPts, rnd.nextInt(256), rnd.nextInt(256));
      var oursView = WeightedSelectView.of(PerasWeightSnapshot.EMPTY, ours).orElseThrow();
      var candView = WeightedSelectView.of(PerasWeightSnapshot.EMPTY, cand).orElseThrow();
      boolean expected = legacy.preferCandidate(ours.tipView().orElseThrow(), cand.tipView().orElseThrow());
      boolean actual = weighted.preferCandidate(oursView, candView);
      assertEquals(
          expected,
          actual,
          "EMPTY fuzz trial "
              + trial
              + " oursLen="
              + oursLen
              + " candLen="
              + candLen);
      // Fragment-level evaluation (common anchor, within k) agrees too.
      var decision =
          weighted.evaluate(PerasWeightSnapshot.EMPTY, ours, cand, 2160);
      assertEquals(
          expected
              ? PerasChainOrder.FragmentDecision.PREFER_CANDIDATE
              : PerasChainOrder.FragmentDecision.KEEP_OURS,
          decision,
          "EMPTY evaluate trial " + trial);
    }
  }

  /** Build a suffix chain after {@code anchor}: consecutive blockNos, increasing slots. */
  private static List<FragmentPoint> chainAfter(
      FragmentPoint anchor, int len, long seedBase, Random rnd) {
    List<FragmentPoint> pts = new ArrayList<>();
    long slot = anchor.slot();
    for (int i = 1; i <= len; i++) {
      slot += 1 + rnd.nextInt(20);
      pts.add(point(slot, anchor.blockNo() + i, seedBase + i));
    }
    return pts;
  }

  // ---- shorter-but-heavier wins; equal weight falls back to Praos ----

  @Test
  void shorterBoostedForkBeatsLongerUnboostedFork() {
    ChainOrder legacy = ChainOrder.conway();
    PerasChainOrder weighted = new PerasChainOrder(legacy);
    FragmentPoint anchor = point(100, 10, 7);
    List<FragmentPoint> oursPts =
        List.of(point(101, 11, 11), point(102, 12, 12), point(103, 13, 13), point(104, 14, 14), point(105, 15, 15));
    List<FragmentPoint> candPts = List.of(point(101, 11, 21), point(102, 12, 22));
    AnchoredFragmentView ours = fragment(anchor, oursPts, 0xA0, 0x10);
    AnchoredFragmentView cand = fragment(anchor, candPts, 0xB0, 0xFF);
    PerasWeightSnapshot snap =
        PerasWeightSnapshot.EMPTY.add(candPts.get(1).slot(), candPts.get(1).hash(), 10L);
    // cand total = blockNo 12 + boost 10 = 22 > ours 15 + 0.
    assertEquals(
        PerasChainOrder.FragmentDecision.PREFER_CANDIDATE,
        weighted.evaluate(snap, ours, cand, 2160));
    // Legacy alone refuses the shorter candidate (raw blockNo) — the gap P2 closes.
    assertFalse(
        legacy.preferCandidate(ours.tipView().orElseThrow(), cand.tipView().orElseThrow()));
  }

  @Test
  void equalTotalWeightFallsBackToExactPraosTiebreak() {
    ChainOrder legacy = ChainOrder.conway();
    PerasChainOrder weighted = new PerasChainOrder(legacy);
    FragmentPoint anchor = point(100, 98, 7);
    // Ours: blockNo 100, no boost. Cand: blockNo 98 + boost 2 = 100. In-window slots.
    AnchoredFragmentView ours =
        fragment(anchor, List.of(point(102, 99, 31), point(104, 100, 32)), 0xA0, 0x80);
    List<FragmentPoint> candPts = List.of(point(103, 99, 41));
    // cand tip blockNo must be 98+... rebuild: anchor 98 -> cand points blockNo 99 only (len 1);
    // use boost 1 on tip: total 99+1=100. Slots: ours tip 104, cand tip 103 (dist 1 <= 5).
    AnchoredFragmentView candLowVrf = fragment(anchor, candPts, 0xB0, 0x40); // smaller VRF wins
    AnchoredFragmentView candHighVrf = fragment(anchor, candPts, 0xB0, 0x90); // larger VRF loses
    PerasWeightSnapshot snap =
        PerasWeightSnapshot.EMPTY.add(candPts.get(0).slot(), candPts.get(0).hash(), 1L);
    assertEquals(
        PerasChainOrder.FragmentDecision.PREFER_CANDIDATE,
        weighted.evaluate(snap, ours, candLowVrf, 2160),
        "equal weight, in-window smaller VRF: Praos tiebreak prefers candidate");
    assertEquals(
        PerasChainOrder.FragmentDecision.KEEP_OURS,
        weighted.evaluate(snap, ours, candHighVrf, 2160),
        "equal weight, larger VRF: keep ours (first-seen)");
  }

  // ---- common-anchor normalization ----

  @Test
  void slidingAnchorsDoNotDoubleCountSharedBoosts() {
    PerasChainOrder weighted = new PerasChainOrder(ChainOrder.conway());
    // Common chain: genesis-ish anchor G -> S (boosted 10) -> A. Ours hangs off G; cand off A
    // (later sliding anchor). Raw sums would credit S's boost to ours only; normalized suffixes
    // (after A) exclude S on BOTH sides.
    FragmentPoint g = point(10, 1, 51);
    FragmentPoint s = point(11, 2, 52);
    FragmentPoint a = point(12, 3, 53);
    FragmentPoint oursTip = point(13, 4, 54);
    FragmentPoint candTip = point(13, 4, 55);
    AnchoredFragmentView ours = fragment(g, List.of(s, a, oursTip), 0xA0, 0x80);
    AnchoredFragmentView cand = fragment(a, List.of(candTip), 0xB0, 0xFF);
    PerasWeightSnapshot snap = PerasWeightSnapshot.EMPTY.add(s.slot(), s.hash(), 10L);
    var normalized = PerasChainOrder.normalizeToCommonAnchor(ours, cand).orElseThrow();
    assertEquals(
        a, normalized.candidateSuffix().anchor().orElseThrow(), "intersection is A for both");
    assertEquals(List.of(oursTip), normalized.oursSuffix().points());
    assertEquals(List.of(candTip), normalized.candidateSuffix().points());
    // Equal suffix weights (both blockNo 4, no suffix boosts): tiebreak keeps ours (worse VRF
    // candidate) — S's +10 must NOT leak into either side's comparison.
    assertEquals(
        PerasChainOrder.FragmentDecision.KEEP_OURS,
        weighted.evaluate(snap, ours, cand, 2160));
    // And structurally: extending cand past ours switches (extension), boost-independent.
    FragmentPoint candNext = point(14, 5, 56);
    AnchoredFragmentView candLonger = fragment(a, List.of(candTip, candNext), 0xB0, 0xFF);
    assertEquals(
        PerasChainOrder.FragmentDecision.PREFER_CANDIDATE,
        weighted.evaluate(snap, ours, candLonger, 2160));
  }

  @Test
  void splicePrefixMakesSlidingAnchorComparableAndDisjointStaysRefused() {
    FragmentPoint g = point(10, 1, 61);
    FragmentPoint a = point(11, 2, 62);
    FragmentPoint b = point(12, 3, 63);
    FragmentPoint tip = point(13, 4, 64);
    AnchoredFragmentView cand = fragment(b, List.of(tip), 0xB0, 0x10);
    // Prefix [g, a, b] splices cand to anchor b with points [tip] (b already the anchor) — and a
    // prefix ending BEFORE b splices the gap blocks in front.
    var spliced = PerasChainOrder.splicePrefix(List.of(g, a, b), cand).orElseThrow();
    assertEquals(List.of(tip), spliced.points());
    AnchoredFragmentView candFromA = fragment(a, List.of(b, tip), 0xB0, 0x10);
    var spliced2 = PerasChainOrder.splicePrefix(List.of(g, a), candFromA).orElseThrow();
    assertEquals(List.of(b, tip), spliced2.points(), "anchor already on prefix: points unchanged");
    // Anchor not on the prefix: no splice (caller refuses / falls back — never invents history).
    assertTrue(PerasChainOrder.splicePrefix(List.of(g, a), cand).isEmpty());
    // Disjoint non-genesis fragments normalize to nothing.
    FragmentPoint foreign = point(20, 2, 99);
    AnchoredFragmentView foreignFrag = fragment(foreign, List.of(point(21, 3, 98)), 0xC0, 0x10);
    assertTrue(PerasChainOrder.normalizeToCommonAnchor(candFromA, foreignFrag).isEmpty());
    PerasChainOrder weighted = new PerasChainOrder(ChainOrder.conway());
    assertEquals(
        PerasChainOrder.FragmentDecision.NO_COMMON_ANCHOR,
        weighted.evaluate(
            PerasWeightSnapshot.EMPTY.add(tip.slot(), tip.hash(), 1_000L),
            candFromA,
            foreignFrag,
            2160));
  }

  // ---- strict length-based k (CON-22) ----

  @Test
  void boostedForkDeeperThanKEvenAtMainnetKIsStillRefused() {
    PerasChainOrder weighted = new PerasChainOrder(ChainOrder.conway());
    int k = 2160;
    FragmentPoint anchor = point(0, 0, 71);
    // Ours: k+1 blocks after the anchor. Cand: 1 block + boost 1,000,000.
    List<FragmentPoint> oursPts = new ArrayList<>();
    for (int i = 1; i <= k + 1; i++) {
      oursPts.add(point(i, i, 1000L + i));
    }
    FragmentPoint candTip = point(1, 1, 9999);
    AnchoredFragmentView ours = fragment(anchor, oursPts, 0xA0, 0x10);
    AnchoredFragmentView cand = fragment(anchor, List.of(candTip), 0xB0, 0xFF);
    PerasWeightSnapshot snap =
        PerasWeightSnapshot.EMPTY.add(candTip.slot(), candTip.hash(), 1_000_000L);
    assertEquals(
        PerasChainOrder.FragmentDecision.ROLLBACK_TOO_DEEP,
        weighted.evaluate(snap, ours, cand, k),
        "CON-22: length-based k — weight never extends the rollback window");
    // Exactly k of rollback is allowed (boundary inclusive), and the boost then wins.
    AnchoredFragmentView oursAtK =
        fragment(anchor, oursPts.subList(0, k), 0xA0, 0x10);
    assertEquals(
        PerasChainOrder.FragmentDecision.PREFER_CANDIDATE,
        weighted.evaluate(snap, oursAtK, cand, k));
  }

  @Test
  void emptySuffixSemanticsMatchWithEmptyFragment() {
    PerasChainOrder weighted = new PerasChainOrder(ChainOrder.conway());
    FragmentPoint anchor = point(10, 5, 81);
    FragmentPoint next = point(11, 6, 82);
    AnchoredFragmentView oursEmpty = AnchoredFragmentView.emptyAt(Optional.of(anchor));
    AnchoredFragmentView cand = fragment(anchor, List.of(next), 0xB0, 0xFF);
    AnchoredFragmentView oursFull = fragment(anchor, List.of(next), 0xA0, 0x10);
    // Strict extension switches; empty candidate never switches.
    assertEquals(
        PerasChainOrder.FragmentDecision.PREFER_CANDIDATE,
        weighted.evaluate(PerasWeightSnapshot.EMPTY, oursEmpty, cand, 2160));
    assertEquals(
        PerasChainOrder.FragmentDecision.KEEP_OURS,
        weighted.evaluate(PerasWeightSnapshot.EMPTY, oursFull, oursEmpty, 2160));
    assertEquals(
        PerasChainOrder.FragmentDecision.KEEP_OURS,
        weighted.evaluate(PerasWeightSnapshot.EMPTY, oursEmpty, oursEmpty, 2160));
  }

  @Test
  void withinRollbackLengthIsPureLength() {
    assertTrue(PerasChainOrder.withinRollbackLength(2160, 2160));
    assertFalse(PerasChainOrder.withinRollbackLength(2161, 2160));
    assertTrue(PerasChainOrder.withinRollbackLength(0, 0));
  }
}
