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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.forge.AuthoritativeVerdictCsv.Verdict;
import com.zw3rk.bean.node.forge.ForgeWinRateSummary.Summary;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * TDD for {@link ForgeWinRateSummary} — the inherent/fixable loss split and the headline win rate.
 * The load-bearing invariant is that <b>pending is excluded from the denominator</b> (the whole
 * reason the follow-back reported ~0%: it folded "could not tell" into ORPHANED).
 */
final class ForgeWinRateSummaryTest {

  private static String h(int i) {
    return String.format("%064x", i);
  }

  private static Verdict v(int i, AdoptionStatus s) {
    return new Verdict(5000 + i, h(i), s, s == AdoptionStatus.UNKNOWN ? "" : "t");
  }

  @Test
  void winRateIsLandedOverDecidedExcludingPending() {
    // 8 landed + 2 orphaned + 3 pending. The follow-back would report 8/13 ≈ 62% (or worse, folding
    // pending into orphaned → ~0%). The authoritative rate excludes pending: 8/10 = 80%.
    List<Verdict> vs = new ArrayList<>();
    for (int i = 0; i < 8; i++) {
      vs.add(v(i, AdoptionStatus.ADOPTED));
    }
    vs.add(v(8, AdoptionStatus.ORPHANED));
    vs.add(v(9, AdoptionStatus.ORPHANED));
    for (int i = 10; i < 13; i++) {
      vs.add(v(i, AdoptionStatus.UNKNOWN));
    }
    Summary s = ForgeWinRateSummary.of(vs, Map.of());
    assertEquals(13, s.total());
    assertEquals(10, s.decided());
    assertEquals(8, s.landed());
    assertEquals(2, s.orphaned());
    assertEquals(3, s.pending());
    assertEquals(80.0, s.winRatePct(), 1e-9);
  }

  @Test
  void pendingOnlyNeverDragsWinRateToZero() {
    // The exact stranded-producer failure the follow-back exhibited: everything is pending. The
    // authoritative summary reports 0 decided and a 0-safe rate — NOT a false 0% adoption.
    List<Verdict> vs = List.of(v(0, AdoptionStatus.UNKNOWN), v(1, AdoptionStatus.UNKNOWN));
    Summary s = ForgeWinRateSummary.of(vs, Map.of());
    assertEquals(0, s.decided());
    assertEquals(0, s.landed());
    assertEquals(2, s.pending());
    assertEquals(0.0, s.winRatePct(), 1e-9, "no divide-by-zero; 0 decided → 0% (not NaN)");
  }

  @Test
  void splitsOrphansIntoInherentFixableAndUnclassified() {
    // 3 orphans: one VRF (inherent), one propagation (fixable), one with no loss_kind
    // (unclassified).
    List<Verdict> vs =
        List.of(
            v(0, AdoptionStatus.ADOPTED),
            v(1, AdoptionStatus.ORPHANED),
            v(2, AdoptionStatus.ORPHANED),
            v(3, AdoptionStatus.ORPHANED));
    Map<String, String> loss = Map.of(h(1), "vrf", h(2), "propagation"); // h(3) unclassified
    Summary s = ForgeWinRateSummary.of(vs, loss);
    assertEquals(1, s.inherentLoss(), "vrf → inherent (irreducible luck)");
    assertEquals(1, s.fixableLoss(), "propagation → fixable (forge-on-fork)");
    assertEquals(1, s.unclassifiedLoss(), "orphan with no loss_kind → unclassified");
    assertEquals(3, s.orphaned());
    assertEquals(25.0, s.winRatePct(), 1e-9); // 1 landed / 4 decided
  }

  @Test
  void renderMentionsNetworkRateAndSplit() {
    List<Verdict> vs = List.of(v(0, AdoptionStatus.ADOPTED), v(1, AdoptionStatus.ORPHANED));
    String text = ForgeWinRateSummary.of(vs, Map.of(h(1), "propagation")).render("preprod");
    assertTrue(text.contains("preprod"), text);
    assertTrue(text.contains("50"), "the 1/2 = 50% headline is present: " + text);
    assertTrue(
        text.toLowerCase(java.util.Locale.ROOT).contains("fixable"),
        "the loss split is surfaced: " + text);
  }

  @Test
  void emptyInputIsAllZero() {
    Summary s = ForgeWinRateSummary.of(List.of(), Map.of());
    assertEquals(0, s.total());
    assertEquals(0.0, s.winRatePct(), 1e-9);
  }

  @Test
  void windowScoresOnlyTheMostRecentForges() {
    // 20 verdicts oldest→newest: the first 10 orphaned, the last 10 adopted. All-time is 50%, but a
    // window of 10 sees only the recent adopted tail → 100%. This is the rolling-recency knob the
    // `make forge-winrate` monitor uses to reflect a fix (e.g. peer-rank-adoption) that only just
    // landed, instead of dragging the headline down with pre-fix history.
    List<Verdict> vs = new ArrayList<>();
    for (int i = 0; i < 10; i++) {
      vs.add(v(i, AdoptionStatus.ORPHANED));
    }
    for (int i = 10; i < 20; i++) {
      vs.add(v(i, AdoptionStatus.ADOPTED));
    }
    assertEquals(50.0, ForgeWinRateSummary.of(vs, Map.of()).winRatePct(), 1e-9, "all-time = 50%");
    Summary w = ForgeWinRateSummary.ofWindow(vs, 10, Map.of());
    assertEquals(10, w.total(), "window scores only the last 10 forges");
    assertEquals(10, w.landed());
    assertEquals(0, w.orphaned());
    assertEquals(100.0, w.winRatePct(), 1e-9, "recent tail = 100%");
  }

  @Test
  void windowLargerThanInputOrNonPositiveMeansAll() {
    List<Verdict> vs = List.of(v(0, AdoptionStatus.ADOPTED), v(1, AdoptionStatus.ORPHANED));
    assertEquals(2, ForgeWinRateSummary.ofWindow(vs, 0, Map.of()).total(), "window<=0 ⇒ all");
    assertEquals(2, ForgeWinRateSummary.ofWindow(vs, 99, Map.of()).total(), "window>size ⇒ all");
    assertEquals(50.0, ForgeWinRateSummary.ofWindow(vs, 99, Map.of()).winRatePct(), 1e-9);
  }
}
