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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.ForgeSyncGate;
import com.zw3rk.bean.node.MultiPeerFollower;
import org.junit.jupiter.api.Test;

/**
 * Regression for the 2026-07-20 leios ~512-block private fork
 * (lode/research/consensus/2026-07-21-leios-512-block-fork-rca.md; fix plan
 * lode/plan/forge-veto-ahead-on-private-fork.md).
 *
 * <p>bean's leios producer forked ~512 blocks ABOVE canonical (bean ~68499 vs canonical 67987)
 * because every forge/fork-choice gate fails open when bean is AHEAD: it kept solo-forging on a
 * private fork through a follow/delivery drought, and its own forges masked the tip-advance stall
 * watchdog. The node.log signature, verbatim: {@code [multipeer] PARTITION: no network-delivered
 * block for 440s while our own forges advanced the tip by 15 block(s) (~7 expected, 0 seen …)}.
 *
 * <p>The fix — {@link ForgeSyncGate#aheadOnPrivateFork} — vetoes forging exactly in that state, so
 * bean's tip freezes, the network out-grows it, and the existing longest-chain reorg reclaims bean
 * (bounding the fork far inside k, no genesis resync). This pins the incident signature so a future
 * regression of the "ahead ⇒ every gate fails open" class fails loudly.
 */
final class Regression_leios512_forge_veto_ahead_on_private_fork {

  private static final long NOW = 1_700_000_000_000L;
  private static final double F = 0.05; // magic-164 active-slot coefficient (all live nets)

  @Test
  void aheadOnPrivateForkThroughADeliveryDrought_vetoes() {
    // The verbatim node.log stall: bean at 68499, last genuine peer delivery was 68484 (15
    // self-forges
    // ago), 440s of ZERO network deliveries. Canonical (67987) is far below — bean is strictly
    // ahead.
    // expected network blocks = 0.05*440 − 15 = 7 ≥ 7 ⇒ a 0-delivery window is implausible ⇒ VETO.
    // The canonical chain (67987, forking below bean's tip) is the peer chain off ours that E53
    // requires as positive fork evidence.
    MultiPeerFollower.NetworkDeliveryStamp lastDelivery =
        new MultiPeerFollower.NetworkDeliveryStamp(NOW - 440_000, 68_484, 0L);
    assertTrue(
        ForgeSyncGate.aheadOnPrivateFork(68_499, 67_987, lastDelivery, 15, true, NOW, F),
        "the leios-512 fork signature (ahead + 440s/15-self-forge drought) MUST veto — the missing"
            + " floor");
  }

  @Test
  void healthyAheadRightAfterForging_doesNotVeto() {
    // Control: bean one block ahead of a peer delivery 40s ago (the normal "just forged, network
    // will
    // adopt" case). expected = 0.05*40 − 1 = 1 < 7 ⇒ no partition ⇒ forge normally. Guards the fix
    // against over-vetoing legitimate leader-slot forges.
    MultiPeerFollower.NetworkDeliveryStamp fresh =
        new MultiPeerFollower.NetworkDeliveryStamp(NOW - 40_000, 68_484, 0L);
    assertFalse(
        ForgeSyncGate.aheadOnPrivateFork(68_485, 68_484, fresh, 1, true, NOW, F),
        "a healthy 1-block lead with a fresh delivery must NOT veto (no false-positive missed"
            + " forge)");
  }
}
