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
import com.zw3rk.bean.network.protocols.Tip;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The TURBO snapshot-residue span computation (lode/plan/turbo-snapshot-residue.md): after a
 * Mithril snapshot boot at point S with the network at tip T, turbo bulk-fetches the SETTLED span
 * {@code [S, T−k]} (k = security parameter) and hands the volatile tail {@code (T−k, T]} to the
 * serial live follower. These are the pure decisions that compute that boundary — conservatively
 * (min-across-peers, never regressing), skip a residue below a range unit, and re-extend when T
 * advances mid-turbo.
 */
final class SettledResidueSpanTest {

  private static final long K = 2160; // mainnet/preprod security parameter (blocks)

  private static Tip tip(long slot, long blockNo) {
    return new Tip(Point.at(slot, new byte[] {(byte) blockNo}), blockNo);
  }

  // --- conservative tip: the LEAST-advanced peer, ignoring origin -------------------------------

  @Test
  void conservativeTipIsTheMinBlockNoPeer() {
    // A peer that has raced ahead must not make us treat as settled a block the laggier peers have
    // not confirmed — take the smallest blockNo across peers.
    Optional<Tip> t =
        SettledResidueSpan.conservativeTip(List.of(tip(1000, 500), tip(980, 490), tip(1010, 510)));
    assertTrue(t.isPresent());
    assertEquals(490, t.get().blockNo(), "the conservative tip is the least-advanced peer");
  }

  @Test
  void conservativeTipIgnoresOriginTips() {
    // A peer at origin (blockNo 0 / origin point) reports no concrete tip — it must not drag the
    // conservative tip to origin.
    Tip origin = new Tip(Point.ORIGIN, 0);
    Optional<Tip> t = SettledResidueSpan.conservativeTip(List.of(origin, tip(1000, 500)));
    assertTrue(t.isPresent());
    assertEquals(500, t.get().blockNo(), "origin tips are ignored");
  }

  @Test
  void conservativeTipEmptyWhenNoPeerReportsAConcreteTip() {
    assertTrue(SettledResidueSpan.conservativeTip(List.of()).isEmpty());
    assertTrue(
        SettledResidueSpan.conservativeTip(List.of(new Tip(Point.ORIGIN, 0))).isEmpty(),
        "all-origin ⇒ no concrete tip");
  }

  // --- settled boundary height (k blocks below the tip) -----------------------------------------

  @Test
  void settledBoundaryIsKBlocksBelowTheTip() {
    assertEquals(100_000 - K, SettledResidueSpan.settledBoundaryHeight(100_000, K));
  }

  @Test
  void settledBoundaryNeverNegative() {
    assertEquals(0, SettledResidueSpan.settledBoundaryHeight(100, K), "clamp below-k tips to 0");
  }

  // --- monotone non-regression across re-probes -------------------------------------------------

  @Test
  void boundaryNeverRegresses() {
    // A later probe that returns a LOWER tip (a laggier peer answered, or a shallow rollback) must
    // not move the settled boundary backward — turbo already fetched those blocks as settled.
    assertEquals(5000, SettledResidueSpan.monotoneBoundary(5000, 4800));
    assertEquals(5200, SettledResidueSpan.monotoneBoundary(5000, 5200), "but it advances forward");
  }

  // --- worthTurbo: skip a residue below one range unit ------------------------------------------

  @Test
  void worthTurboOnlyWhenAtLeastOneFullUnitIsSettled() {
    assertTrue(SettledResidueSpan.worthTurbo(1000, 1000), "exactly one unit ⇒ turbo");
    assertTrue(SettledResidueSpan.worthTurbo(2500, 1000));
    assertFalse(SettledResidueSpan.worthTurbo(999, 1000), "less than one unit ⇒ skip (degenerate)");
    assertFalse(SettledResidueSpan.worthTurbo(0, 1000));
  }

  // --- plan: end-to-end first-pass decision -----------------------------------------------------

  @Test
  void planTurbosTheSettledResidueOfAStaleSnapshot() {
    // Snapshot at block 90_000; the conservative peer tip is block 100_000. Settled boundary =
    // 100_000 − 2160 = 97_840; settled residue = 97_840 − 90_000 = 7_840 ≥ unit(1000) ⇒ turbo.
    SettledResidueSpan.Plan p =
        SettledResidueSpan.plan(90_000, List.of(tip(2_000_000, 100_000)), K, 1000, 90_000);
    assertTrue(p.turbo());
    assertEquals(90_000, p.fromBlockNo());
    assertEquals(100_000 - K, p.boundaryBlockNo());
    assertEquals(7_840, p.settledBlocks());
  }

  @Test
  void planSkipsWhenTheSettledResidueIsBelowAUnit() {
    // Snapshot at 99_000, tip 100_000 ⇒ boundary 97_840, which is BELOW the snapshot ⇒ 0 settled.
    SettledResidueSpan.Plan p =
        SettledResidueSpan.plan(99_000, List.of(tip(2_000_000, 100_000)), K, 1000, 99_000);
    assertFalse(p.turbo(), "the whole residue is within k of the tip — nothing to turbo");
    assertEquals(0, p.settledBlocks());
  }

  @Test
  void planSkipsWhenNoConcreteTip() {
    SettledResidueSpan.Plan p =
        SettledResidueSpan.plan(90_000, List.of(new Tip(Point.ORIGIN, 0)), K, 1000, 90_000);
    assertFalse(p.turbo());
  }

  @Test
  void planDoesNotRegressBelowThePreviousBoundary() {
    // The previous pass already reached boundary 97_840; a fresh probe from a laggier peer (tip
    // 98_000 ⇒ boundary 95_840) must not plan a backward span.
    SettledResidueSpan.Plan p =
        SettledResidueSpan.plan(90_000, List.of(tip(2_000_000, 98_000)), K, 1000, 97_840);
    assertEquals(97_840, p.boundaryBlockNo(), "boundary held at the monotone high-water mark");
    assertFalse(p.turbo(), "no NEW settled blocks beyond the previous boundary ⇒ nothing more");
  }

  // --- iterate / re-extend when T advanced mid-turbo --------------------------------------------

  @Test
  void reExtendsForAnyForwardAdvanceToTrackTheTip() {
    // Defect 2 (#200): track the advancing tip — re-extend on ANY forward advance of the settled
    // boundary (a full unit, OR a sub-unit tail), so the handoff reaches the CURRENT T−k (within k
    // of the live tip). Handing off after only a ≥unit advance stranded the boundary at a stale
    // early T−k, up to unit+k behind the tip that kept advancing.
    assertTrue(SettledResidueSpan.shouldReExtend(97_840, 99_000), "a full-unit advance re-extends");
    assertTrue(
        SettledResidueSpan.shouldReExtend(97_840, 98_340), "and a sub-unit advance re-extends too");
  }

  @Test
  void doesNotReExtendWhenTheBoundaryIsStaticOrRegressed() {
    // Only a static boundary (no new settled blocks) — or a regressed probe — hands off; turbo has
    // caught the settled frontier up to the current tip.
    assertFalse(SettledResidueSpan.shouldReExtend(97_840, 97_840), "no advance ⇒ hand off");
    assertFalse(
        SettledResidueSpan.shouldReExtend(97_840, 96_000),
        "a lower fresh boundary never re-extends");
  }
}
