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

import com.zw3rk.bean.node.MultiPeerFollower.StallResponse;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression for #136 (lode/research/consensus/chainsync-stall-rca.md). On the live Preview
 * producer the multi-peer tip would freeze &gt;150 s while every connected peer was caught up to us
 * (`network 0`) — a quiet network / poor cold-restart peer set, NOT a single stuck best-peer. The
 * #69 watchdog then fired {@code forceReconnectAll()} <b>unconditionally</b>, closing every session
 * including the outbound diffusion duplexes ({@code N2nDuplex} per connection). A forge landing
 * right after that teardown propagated to <b>0 peers</b> → born-orphan on a losing fork (4410133
 * gap=93, 4410139). The fix gates the blunt reconnect on a peer actually being ahead of our tip: in
 * the all-caught-up case the decision must be {@link StallResponse#PRESERVE_DIFFUSION}, keeping the
 * diffusion surface up and awaiting fresh peers — while a genuine fetch-stall (a peer ahead) still
 * reconnects, so real-stall recovery does not regress. In the {@code regression} spirit but in the
 * package proper, since the gated decision is package-private (cf. {@code Regression_130_*}).
 */
final class Regression_136_quiet_stall_preserves_diffusion {

  /** Reproduce the observed stall: ~18 peers, every one caught up to our tip (none ahead). */
  @Test
  void allPeersCaughtUpToUsDoesNotTearDownDiffusion() {
    long ourTip = 4_410_133L; // bean's frozen tip at the stall
    List<Long> caughtUp = new ArrayList<>();
    for (int i = 0; i < 18; i++) {
      caughtUp.add(ourTip); // every peer reports OUR tip as its candidate — nobody is ahead
    }
    assertEquals(
        StallResponse.PRESERVE_DIFFUSION,
        MultiPeerFollower.stallResponse(ourTip, caughtUp),
        "a quiet stall (no peer ahead) must preserve the diffusion duplexes, not"
            + " forceReconnectAll");
  }

  /**
   * A peer that finally surfaces a higher tip flips the decision back to a recovering reconnect.
   */
  @Test
  void aFreshPeerAheadStillRecoversByReconnecting() {
    long ourTip = 4_410_133L;
    List<Long> tips = new ArrayList<>();
    for (int i = 0; i < 17; i++) {
      tips.add(ourTip); // the stale peer set
    }
    tips.add(ourTip + 6); // a freshly-dialed peer on the live chain, 6 blocks ahead
    assertEquals(
        StallResponse.RECONNECT,
        MultiPeerFollower.stallResponse(ourTip, tips),
        "a genuine fetch-stall (a peer ahead) must still reconnect — no recovery regression");
  }
}
