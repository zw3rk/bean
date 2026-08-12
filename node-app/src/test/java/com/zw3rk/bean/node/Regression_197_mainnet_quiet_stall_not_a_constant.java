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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.MultiPeerFollower.StallResponse;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression for the <b>#197 base-rate defect</b> (2026-08-12 mainnet review): the quiet-stall
 * escalation gate was a per-network CONSTANT, so on mainnet it was unconditional.
 *
 * <p><b>The defect.</b> {@code expectedBlocksInWindow} was computed from the FIXED {@link
 * MultiPeerFollower#STALL_RECOVERY_MILLIS} window ({@code f × 150 s}), never from the freeze
 * actually observed. On mainnet that is {@code 0.05 × 150 = 7.5}, which is {@code ≥ 7.0} for every
 * fire, for ever — so {@code quietWindowImplausible} was true by construction, the #136
 * preserve-first branch was unreachable, and EVERY 150 s tip freeze blunt-reconnected on the first
 * fire.
 *
 * <p><b>The evidence it was a false positive.</b> Over 27 fires in 8 days on the live mainnet
 * producer, 26/27 frozen windows spanned CONTIGUOUS canonical block heights (the real inter-block
 * gaps were 154-217 s) and the next block was minted 1-64 s AFTER the reconnect. The blunt recovery
 * destroyed warm bearers (observed uptimes 6.5 h and 3.4 h) ~3.4×/day and every peer resumed from
 * the identical point. The base-rate error: {@code (1−f)^150 ≈ 4.5e-4} is a PER-GAP probability, but
 * mainnet has ~4300 gaps/day, so ~2/day are expected by chance — and the predicate was being applied
 * to a window SELECTED for being empty, where "0 blocks seen" carries no information at all.
 *
 * <p><b>The fix (two parts).</b> (1) The evidence is now the expectation over the <em>observed</em>
 * freeze — {@code f × consecutiveQuietStalls × 150 s} — so it GROWS with the event instead of being
 * a network constant. (2) A blunt recovery taken with NO positive evidence (no peer ahead) must
 * clear the higher {@link MultiPeerFollower#BLIND_RECOVERY_EXPECTED_BLOCKS} bar, not the partition
 * watch's e⁻⁷ bar. On mainnet the first fire (7.5 expected) is now indistinguishable from an
 * ordinary gap and preserves diffusion; the freeze must reach ~300 s before a blind reconnect is
 * taken. A denser net still escalates on the first fire, and a peer provably ahead still escalates
 * immediately — both are unchanged.
 */
final class Regression_197_mainnet_quiet_stall_not_a_constant {

  /** Live mainnet / preview / preprod / leios density: f = 0.05 on 1 s slots. */
  private static final double MAINNET_F = 0.05;

  private static List<Long> caughtUpPeers(long ourTip, int n) {
    List<Long> tips = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      tips.add(ourTip); // every peer's candidate froze WITH the stall — nobody looks ahead
    }
    return tips;
  }

  /**
   * THE DEFECT (red before the fix). The loop fed {@code stallResponse} a constant; it must feed the
   * expectation over the freeze it actually observed, which grows one 150 s window per fire.
   */
  @Test
  void expectedBlocksTracksTheObservedFreezeNotAFixedWindow() {
    assertEquals(
        7.5,
        MultiPeerFollower.expectedBlocksInFrozenWindow(1, MAINNET_F),
        1e-9,
        "one fire ⇒ the tip has been frozen one 150 s window ⇒ 7.5 blocks expected");
    assertEquals(
        15.0,
        MultiPeerFollower.expectedBlocksInFrozenWindow(2, MAINNET_F),
        1e-9,
        "two consecutive fires on the SAME frozen tip ⇒ ≥300 s frozen ⇒ 15 expected");
    assertEquals(
        30.0,
        MultiPeerFollower.expectedBlocksInFrozenWindow(4, MAINNET_F),
        1e-9,
        "the evidence must keep growing — a constant carries no per-event information");
    assertEquals(
        0.0,
        MultiPeerFollower.expectedBlocksInFrozenWindow(3, 0.0),
        1e-9,
        "unknown density stays unknown (0.0) — the pre-#197 preserve-first behaviour");
  }

  /**
   * THE DEFECT (red before the fix): on mainnet the FIRST fire is an ordinary inter-block gap 26
   * times out of 27, so it must preserve diffusion rather than tear down every warm bearer.
   */
  @Test
  void mainnetFirstFirePreservesDiffusion() {
    long ourTip = 12_345_678L;
    assertEquals(
        StallResponse.PRESERVE_DIFFUSION,
        MultiPeerFollower.stallResponse(
            ourTip,
            caughtUpPeers(ourTip, 20),
            1,
            MultiPeerFollower.expectedBlocksInFrozenWindow(1, MAINNET_F)),
        "150 s frozen on mainnet is an ordinary gap (~2/day by chance, 26/27 observed) — a blind"
            + " blunt reconnect there is a false positive that destroys warm bearers");
  }

  /**
   * The never-wedge side stays intact: a freeze that PERSISTS to a second window escalates. This is
   * both the #136 fallback and the point at which the density evidence itself becomes conclusive
   * (15 expected ⇒ P(zero) = e⁻¹⁵ ≈ 3e-7).
   */
  @Test
  void mainnetSustainedFreezeStillEscalates() {
    long ourTip = 12_345_678L;
    assertEquals(
        StallResponse.RECONNECT_ESCALATED,
        MultiPeerFollower.stallResponse(
            ourTip,
            caughtUpPeers(ourTip, 20),
            2,
            MultiPeerFollower.expectedBlocksInFrozenWindow(2, MAINNET_F)),
        "~300 s frozen with zero blocks IS a wedge — the node must never be left to sit");
  }

  /**
   * ANTI-VACUOUS. The gate must remain a real function of the network's density, not a blanket
   * "always preserve": a net twice as dense crosses the bar within the FIRST 150 s window and still
   * escalates immediately, exactly as #197 intended.
   */
  @Test
  void denserNetStillEscalatesOnTheFirstFire() {
    long ourTip = 4_477_539L;
    assertEquals(
        StallResponse.RECONNECT_ESCALATED,
        MultiPeerFollower.stallResponse(
            ourTip,
            caughtUpPeers(ourTip, 20),
            1,
            MultiPeerFollower.expectedBlocksInFrozenWindow(1, 0.10)),
        "f=0.10 ⇒ 15 blocks expected in the first window ⇒ zero observed is conclusive");
  }

  /** The blind-recovery bar itself: 12 expected blocks, and 7.5 is NOT enough. */
  @Test
  void blindRecoveryBarIsAboveTheMainnetWindowConstant() {
    assertFalse(
        MultiPeerFollower.blindRecoveryWarranted(MAINNET_F * 150),
        "7.5 expected blocks — the mainnet 150 s constant — must NOT warrant a blind reconnect");
    assertTrue(
        MultiPeerFollower.blindRecoveryWarranted(MAINNET_F * 240),
        "12 expected blocks (240 s at f=0.05) ⇒ P(zero) = e⁻¹² ≈ 6.1e-6 ⇒ conclusive");
    assertFalse(
        MultiPeerFollower.blindRecoveryWarranted(0.0), "unknown density is never evidence");
  }

  /**
   * The partition watch's e⁻⁷ bar is DELIBERATELY untouched: it already carries positive evidence
   * (bean's own forges advanced the tip during the delivery drought), so it does not need the higher
   * blind-recovery bar. Recalibrating it here would have been a silent, unrelated change.
   */
  @Test
  void partitionWatchBarIsUnchanged() {
    assertTrue(
        MultiPeerFollower.quietWindowImplausible(7.5),
        "the partition watch keeps its e⁻⁷ bar — it is gated on a self-forge, not blind");
    assertFalse(MultiPeerFollower.quietWindowImplausible(3.0));
    assertTrue(
        MultiPeerFollower.networkPartitionSuspected(150_000L, 1L, 0.10),
        "and its wiring still crosses at the same point (15 − 1 = 14 ≥ 7)");
  }

  /** A peer provably ahead is positive evidence and still wins on the first fire, at any density. */
  @Test
  void peerAheadStillEscalatesImmediately() {
    long ourTip = 12_345_678L;
    List<Long> tips = caughtUpPeers(ourTip, 19);
    tips.add(ourTip + 1);
    assertEquals(
        StallResponse.RECONNECT_PEER_AHEAD,
        MultiPeerFollower.stallResponse(
            ourTip, tips, 1, MultiPeerFollower.expectedBlocksInFrozenWindow(1, MAINNET_F)),
        "positive evidence that a peer holds a block we lack — reconnect at once, as before");
  }

  /**
   * The empirical false-positive budget this change buys, computed from the mainnet gap
   * distribution measured on the live producer (28 552 adopted-block runs, mean gap 20.209 s, a
   * near-exact exponential fit: observed P(gap≥75 s)=0.02494 vs modelled 0.02445).
   */
  @Test
  void falsePositiveBudgetIsThreeOrdersOfMagnitudeSmaller() {
    double meanGapSeconds = 20.209;
    double gapsPerDay = 86_400.0 / meanGapSeconds;
    // Before: one blind reconnect per gap ≥ 150 s (the constant made the first fire unconditional).
    double before = gapsPerDay * Math.exp(-150.0 / meanGapSeconds);
    // After: a blind reconnect needs the SAME frozen tip to survive two 150 s windows.
    double after = gapsPerDay * Math.exp(-300.0 / meanGapSeconds);
    assertTrue(before > 2.0, "the old rule fires ~2-3×/day by chance alone: " + before);
    assertTrue(after < 0.01, "the new rule fires < 0.01×/day by chance: " + after);
    assertTrue(before / after > 1_000.0, "≥3 orders of magnitude fewer blind reconnects");
  }
}
