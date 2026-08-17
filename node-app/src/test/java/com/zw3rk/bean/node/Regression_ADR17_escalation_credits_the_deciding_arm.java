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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Regression for <b>BEAN-ADR-20260817-17</b>: the #197 density predicate cannot change the outcome on
 * any bean network, yet the escalation log credited it with every decision.
 *
 * <p><b>Verified arithmetic.</b> With {@code STALL_PRESERVE_QUIET_WINDOWS = 1}, {@code
 * BLIND_RECOVERY_EXPECTED_BLOCKS = 12}, {@code STALL_RECOVERY_MILLIS = 150 s} and {@code
 * expectedBlocksInFrozenWindow(n, f) = 150 f n}, at f = 0.05 (all four bean networks):
 *
 * <pre>
 *   n = 1 → 7.5  density false, count false → PRESERVE_DIFFUSION
 *   n = 2 → 15.0 density true,  count true  → RECONNECT_ESCALATED (over-determined)
 *   n = 3 → 22.5 density true,  count true  → RECONNECT_ESCALATED (over-determined)
 * </pre>
 *
 * The arms never disagree, so the density arm decides nothing. It first diverges at {@code n = 1} when
 * {@code f ≥ 0.08}.
 *
 * <p><b>What was actually broken.</b> Not the predicate — the claim made about it. The log selected
 * its wording with {@code blindRecoveryWarranted(...)} alone, so it printed "quiet implausible …" on
 * every escalation and credited evidence that decided nothing, while the one reason an operator can
 * act on, {@code ", no fresh peers"}, was unreachable at f = 0.05 and had never been printed.
 *
 * <p><b>Why the arm is kept.</b> It is dormant, not wrong: it IS load-bearing at {@code f ≥ 0.08}, and
 * {@code Regression_197_dense_net_quiet_stall_first_fire_reconnect} plus {@code
 * Regression_197_mainnet_quiet_stall_not_a_constant} pin that dense-net behaviour. Deleting the arm
 * would have meant deleting those assertions. The honest fix is to make the report of it true, which
 * changes no decision and therefore cannot change the false-positive rate.
 */
final class Regression_ADR17_escalation_credits_the_deciding_arm {

  /** Every bean network — mainnet, preprod, preview, leios — runs f = 0.05 on 1 s slots. */
  private static final double BEAN_F = 0.05;

  // ── the negative: the log must not credit an arm that decided nothing ──────

  /**
   * THE DEFECT (red before the fix): on a live bean network every escalation was attributed to the
   * density evidence. It is over-determined — the #136 freeze count alone would have escalated
   * identically — so attributing it to the density arm is false.
   */
  @Test
  void aBeanNetworkEscalationIsOverDeterminedNotDensityDecided() {
    double n2 = MultiPeerFollower.expectedBlocksInFrozenWindow(2, BEAN_F);
    assertTrue(
        MultiPeerFollower.blindRecoveryWarranted(n2),
        "the density arm IS true at the second window (15.0 ≥ 12) — which is why it used to be"
            + " credited");
    assertSame(
        MultiPeerFollower.StallResponse.RECONNECT_ESCALATED,
        MultiPeerFollower.stallResponse(false, 2, n2),
        "and the response is an escalation");
    assertSame(
        MultiPeerFollower.EscalationCause.OVER_DETERMINED,
        MultiPeerFollower.escalationCause(2, n2),
        "…but the freeze count alone would have escalated too, so the density arm decided nothing");
    assertNotEquals(
        MultiPeerFollower.EscalationCause.DENSITY_IMPLAUSIBLE,
        MultiPeerFollower.escalationCause(2, n2),
        "the log must never credit the density evidence on an f=0.05 network");
  }

  /**
   * THE POSITIVE (the quiet case that matters): on a bean network the FIRST quiet window — an ordinary
   * long gap — still preserves diffusion. There is no escalation to attribute at all, and asking for
   * one is a programming error rather than a silently wrong answer.
   */
  @Test
  void aBeanNetworkFirstQuietWindowStillPreservesDiffusion() {
    double n1 = MultiPeerFollower.expectedBlocksInFrozenWindow(1, BEAN_F);
    assertEquals(7.5, n1, 1e-9, "150 s × 0.05 = 7.5 expected blocks on the first window");
    assertSame(
        MultiPeerFollower.StallResponse.PRESERVE_DIFFUSION,
        MultiPeerFollower.stallResponse(false, 1, n1),
        "an ordinary 150 s gap must NOT take the blunt reconnect");
    assertThrows(
        IllegalArgumentException.class,
        () -> MultiPeerFollower.escalationCause(1, n1),
        "there is no escalation to attribute on a preserved window");
  }

  // ── the inertness claim, enumerated ────────────────────────────────────────

  /**
   * The density arm cannot change the outcome for ANY freeze length on a bean network: compare the
   * live response against a density-blind reference across the whole reachable range of n.
   */
  @Test
  void theDensityArmChangesNoOutcomeOnAnyBeanNetwork() {
    for (int n = 1; n <= 20; n++) {
      double expected = MultiPeerFollower.expectedBlocksInFrozenWindow(n, BEAN_F);
      MultiPeerFollower.StallResponse withDensity =
          MultiPeerFollower.stallResponse(false, n, expected);
      MultiPeerFollower.StallResponse densityBlind =
          MultiPeerFollower.stallResponse(false, n, 0.0); // 0.0 ⇒ the arm is off entirely
      assertSame(
          densityBlind,
          withDensity,
          "at f=0.05 the density arm must not change the outcome, window " + n);
      if (n > 1) {
        assertSame(
            MultiPeerFollower.EscalationCause.OVER_DETERMINED,
            MultiPeerFollower.escalationCause(n, expected),
            "every f=0.05 escalation is over-determined, window " + n);
      }
    }
  }

  /**
   * …and it is dormant, not dead: at f ≥ 0.08 the first window escalates on the density arm alone,
   * which is exactly the dense-net behaviour the #197 regressions pin. This is why the arm is kept.
   */
  @Test
  void theArmIsLoadBearingOnADenserNetWhichIsWhyItIsKept() {
    double dense = MultiPeerFollower.expectedBlocksInFrozenWindow(1, 0.08);
    assertEquals(12.0, dense, 1e-9, "150 s × 0.08 = 12.0 — exactly the blind-recovery bar");
    assertSame(
        MultiPeerFollower.StallResponse.RECONNECT_ESCALATED,
        MultiPeerFollower.stallResponse(false, 1, dense),
        "on a dense net the first window IS conclusive");
    assertSame(
        MultiPeerFollower.StallResponse.PRESERVE_DIFFUSION,
        MultiPeerFollower.stallResponse(false, 1, 0.0),
        "…and without the arm it would have preserved — so the arm decides here");
    assertSame(
        MultiPeerFollower.EscalationCause.DENSITY_IMPLAUSIBLE,
        MultiPeerFollower.escalationCause(1, dense),
        "the density arm alone decided, and the log may say so");
    // The divergence threshold, stated as a number so a future recalibration trips this test.
    double justBelow = MultiPeerFollower.expectedBlocksInFrozenWindow(1, 0.079);
    assertSame(
        MultiPeerFollower.StallResponse.PRESERVE_DIFFUSION,
        MultiPeerFollower.stallResponse(false, 1, justBelow),
        "f = 0.079 is still below the bar: the divergence point is f ≥ 0.08");
  }

  /** Unknown density (the default) leaves the count as the sole arm — the pre-#197 behaviour. */
  @Test
  void unknownDensityLeavesTheCountAsTheSoleArm() {
    assertEquals(0.0, MultiPeerFollower.expectedBlocksInFrozenWindow(5, 0.0));
    assertSame(
        MultiPeerFollower.EscalationCause.QUIET_WINDOWS_PERSISTED,
        MultiPeerFollower.escalationCause(2, 0.0),
        "no density ⇒ the freeze count is the only reason, and the log prints exactly that");
  }
}
