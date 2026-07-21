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
 * AHEAD of the network. It fires only when bean is ahead AND a sustained delivery-drought proves
 * the network is producing a competing chain bean can't adopt — reusing {@link
 * MultiPeerFollower#networkPartitionSuspected} (the self-forge-excluding #28 detector) so the
 * "legitimately ahead right after forging" case (a fresh delivery restamp) never trips it.
 *
 * <p>Density is the live {@code activeSlotsPerSecond = 0.05} on every net; the drought bar is
 * {@code QUIET_IMPLAUSIBLE_EXPECTED_BLOCKS = 7.0}, so the fire point is {@code (7 +
 * selfForged)/0.05} s.
 */
final class ForgeVetoAheadTest {

  private static final long NOW = 1_000_000_000L; // fixed clock for deterministic drought math
  private static final double F = 0.05; // active-slot coefficient on all live nets

  private static MultiPeerFollower.NetworkDeliveryStamp stamp(long droughtMillis, long tipBlockNo) {
    return new MultiPeerFollower.NetworkDeliveryStamp(NOW - droughtMillis, tipBlockNo);
  }

  @Test
  void aheadWithSustainedDrought_vetoes() {
    // Ahead by 5 self-forges over a 300 s drought: expected network blocks = 0.05*300 − 5 = 10 ≥ 7.
    // The exact leios-512 shape — bean advancing its own tip while 0 network blocks are delivered.
    assertTrue(
        ForgeSyncGate.aheadOnPrivateFork(95, 90, stamp(300_000, 90), NOW, F),
        "ahead + a sustained (≥7-expected-block) delivery-drought must veto the forge");
  }

  @Test
  void aheadButFreshDelivery_doesNotVeto() {
    // The legitimate "just forged a block the network will adopt" case: a recent delivery restamp
    // (20 s, one self-forge) → expected = 0.05*20 − 1 = 0 < 7 → no veto, bean keeps forging.
    assertFalse(
        ForgeSyncGate.aheadOnPrivateFork(95, 94, stamp(20_000, 94), NOW, F),
        "ahead but the network is still delivering (fresh drought) must NOT veto");
  }

  @Test
  void aheadButNoSelfForgesSinceDelivery_doesNotVeto() {
    // A long drought but bean has not forged since the last delivery (selfForged=0): bean is merely
    // frozen/behind, not deepening a private fork — the existing behind gates own that. No veto.
    assertFalse(
        ForgeSyncGate.aheadOnPrivateFork(95, 90, stamp(300_000, 95), NOW, F),
        "ahead with zero self-forges since the last delivery must NOT veto (not deepening a fork)");
  }

  @Test
  void behind_doesNotVeto() {
    // ourBlockNo < bestCandidateBlockNo — the existing BEHIND_NETWORK / ON_WORSE_FORK gates own
    // this.
    assertFalse(
        ForgeSyncGate.aheadOnPrivateFork(90, 95, stamp(300_000, 90), NOW, F),
        "behind the best candidate must NOT trip the ahead-veto (existing gates cover it)");
  }

  @Test
  void noBaselineStamp_failsOpen() {
    // No network delivery has ever been recorded (fresh boot / devnet) ⇒ fail open, never block.
    assertFalse(
        ForgeSyncGate.aheadOnPrivateFork(95, 90, null, NOW, F),
        "a null delivery baseline must fail open (never veto)");
  }
}
