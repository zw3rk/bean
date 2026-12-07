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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * The AHEAD-on-a-private-fork forge veto (leios-512 fix #1, see
 * lode/plan/forge-veto-ahead-on-private-fork.md). {@link ForgeSyncGate#aheadOnPrivateFork} is the
 * missing floor for the case every other forge/fork-choice gate fails open on: bean is strictly
 * AHEAD of the network. It fires only when bean is ahead, has forged since the last delivery, AND
 * the delivery drought is implausible — reusing {@link MultiPeerFollower#networkPartitionSuspected}
 * so the "legitimately ahead right after forging" case (a fresh delivery restamp) never trips it.
 *
 * <p>Density is the live {@code activeSlotsPerSecond = 0.05} on every net. With positive fork
 * evidence the bar is {@code QUIET_IMPLAUSIBLE_EXPECTED_BLOCKS = 7.0} (fire point {@code (7 +
 * selfForged)/0.05} s); without it, E53's blind tail {@code BLIND_RECOVERY_EXPECTED_BLOCKS = 12.0}
 * ({@code (12 + selfForged)/0.05} s). The E53 cases with a follower and a chain store are in {@link
 * Regression_E53_ahead_fork_veto_needs_fork_evidence}.
 */
final class ForgeVetoAheadTest {

  private static final long NOW = 1_000_000_000L; // fixed clock for deterministic drought math
  private static final double F = 0.05; // active-slot coefficient on all live nets

  private static MultiPeerFollower.NetworkDeliveryStamp stamp(long droughtMillis, long tipBlockNo) {
    return new MultiPeerFollower.NetworkDeliveryStamp(NOW - droughtMillis, tipBlockNo, 0L);
  }

  @Test
  void aheadWithSustainedDroughtAndAForkSeen_vetoes() {
    // Ahead by 5 self-forges over a 300 s drought: expected network blocks = 0.05*300 − 5 = 10 ≥ 7,
    // and a peer chain off ours was seen. The leios-512 shape.
    assertTrue(
        ForgeSyncGate.aheadOnPrivateFork(95, 90, stamp(300_000, 90), 5, true, NOW, F),
        "ahead + fork evidence + a ≥7-expected-block delivery drought must veto the forge");
  }

  @Test
  void aheadWithTheSameDroughtButNoForkSeen_waitsForTheBlindTail() {
    // E53: 10 expected network blocks is below the blind tail (12) when no peer chain off ours was
    // seen — a natural gap or silent peers. 0.05*340 − 5 = 12 crosses it.
    assertFalse(
        ForgeSyncGate.aheadOnPrivateFork(95, 90, stamp(300_000, 90), 5, false, NOW, F),
        "no fork evidence: 10 expected blocks is below the blind tail and must NOT veto");
    assertTrue(
        ForgeSyncGate.aheadOnPrivateFork(95, 90, stamp(340_000, 90), 5, false, NOW, F),
        "no fork evidence but 12 expected blocks (the blind tail) must veto");
  }

  @Test
  void aheadButFreshDelivery_doesNotVeto() {
    // The legitimate "just forged a block the network will adopt" case: a recent delivery restamp
    // (20 s, one self-forge) → expected = 0.05*20 − 1 = 0 < 7 → no veto, bean keeps forging.
    assertFalse(
        ForgeSyncGate.aheadOnPrivateFork(95, 94, stamp(20_000, 94), 1, true, NOW, F),
        "ahead but the network is still delivering (fresh drought) must NOT veto");
  }

  @Test
  void aheadButNoSelfForgesSinceDelivery_doesNotVeto() {
    // A long drought but bean has not forged since the last delivery (selfForged=0): bean is merely
    // frozen, not deepening a private fork — the existing behind gates own that. No veto, whatever
    // the tip height says (E53: it may be the network's block read mid-adoption).
    assertFalse(
        ForgeSyncGate.aheadOnPrivateFork(96, 90, stamp(300_000, 95), 0, true, NOW, F),
        "ahead with zero self-forges since the last delivery must NOT veto (not deepening a fork)");
  }

  @Test
  void behind_doesNotVeto() {
    // ourBlockNo < bestCandidateBlockNo — the existing BEHIND_NETWORK / ON_WORSE_FORK gates own
    // this.
    assertFalse(
        ForgeSyncGate.aheadOnPrivateFork(90, 95, stamp(300_000, 90), 5, true, NOW, F),
        "behind the best candidate must NOT trip the ahead-veto (existing gates cover it)");
  }

  /**
   * AD12 (regression, pins the documented posture): an EQUAL-height tip is not "behind", so the
   * ahead veto still evaluates the drought for it (E53 asserts the competing-chain veto at equal
   * height); only strictly behind fails open.
   */
  @Test
  void ad12EqualHeightIsEvaluatedStrictlyBehindFailsOpen() {
    assertTrue(
        ForgeSyncGate.aheadOnPrivateFork(95, 95, stamp(300_000, 95), 5, true, NOW, F),
        "equal height with a sustained drought and self-forges is evaluated, not failed open");
    assertFalse(
        ForgeSyncGate.aheadOnPrivateFork(95, 96, stamp(300_000, 95), 5, true, NOW, F),
        "strictly behind fails open");
    assertFalse(
        ForgeSyncGate.aheadOnPrivateFork(95, 95, stamp(20_000, 95), 1, true, NOW, F),
        "equal height with a fresh delivery does not veto");
  }

  @Test
  void noBaselineStamp_failsOpen() {
    // No network delivery has ever been recorded (fresh boot / devnet) ⇒ fail open, never block.
    assertFalse(
        ForgeSyncGate.aheadOnPrivateFork(95, 90, null, 5, true, NOW, F),
        "a null delivery baseline must fail open (never veto)");
  }
}
