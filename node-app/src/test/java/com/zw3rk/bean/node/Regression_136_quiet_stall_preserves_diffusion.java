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
 * Regression for #136 (lode/research/consensus/chainsync-stall-rca.md), covering BOTH the original
 * fix and the d650e668 wedge it first introduced.
 *
 * <p><b>Original symptom:</b> the multi-peer tip froze &gt;150 s while every connected peer was
 * caught up to us (`network 0`) — a quiet network / poor cold-restart peer set, not a single stuck
 * best-peer. The #69 watchdog fired {@code forceReconnectAll()} <b>unconditionally</b>, tearing
 * down the outbound diffusion duplexes; a forge right after propagated to 0 peers → born-orphan.
 *
 * <p><b>The wedge the first fix introduced (d650e668, live):</b> gating the reconnect on a peer
 * being ahead made a quiet stall PRESERVE diffusion — but it preserved <em>forever</em>. When the
 * top-up brought no fresh peers ({@code churn: +0 -N … start=[]}) and none ever surfaced a higher
 * tip, nothing flipped it to reconnect and the node WEDGED (stuck &gt;30 min at one tip, missed its
 * forge). The corrected fix preserves only the <b>first</b> quiet window, then escalates to the
 * blunt reconnect — the never-wedge fallback. This test locks all three outcomes.
 */
final class Regression_136_quiet_stall_preserves_diffusion {

  private static List<Long> caughtUpPeers(long ourTip, int n) {
    List<Long> tips = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      tips.add(ourTip); // every peer reports OUR tip as its candidate — nobody is ahead
    }
    return tips;
  }

  /** First quiet window: hold the diffusion duplexes (don't tear them down → no 0-pull orphan). */
  @Test
  void firstQuietWindowPreservesDiffusionNotForceReconnect() {
    long ourTip = 4_410_133L;
    assertEquals(
        StallResponse.PRESERVE_DIFFUSION,
        MultiPeerFollower.stallResponse(ourTip, caughtUpPeers(ourTip, 18), 1),
        "the first quiet-stall window must preserve diffusion, not blanket-reconnect");
  }

  /**
   * The d650e668 wedge: a quiet stall that persists past the preserve window with no fresh peers
   * must ESCALATE to a reconnect — never preserve forever (which wedged the live producer).
   */
  @Test
  void persistentQuietStallEscalatesAndNeverWedges() {
    long ourTip = 4_410_133L; // bean's frozen tip during the live wedge
    // Window 2+ on the same frozen tip, still nobody ahead, still no fresh peers: must reconnect.
    assertEquals(
        StallResponse.RECONNECT_ESCALATED,
        MultiPeerFollower.stallResponse(ourTip, caughtUpPeers(ourTip, 16), 2),
        "a sustained quiet stall must fall back to a reconnect — preserving forever wedges the"
            + " node");
    assertEquals(
        StallResponse.RECONNECT_ESCALATED,
        MultiPeerFollower.stallResponse(ourTip, caughtUpPeers(ourTip, 16), 5),
        "and it keeps reconnecting while the freeze persists (never wedges)");
  }

  /** A fresh peer surfacing a higher tip is a real fetch-stall — reconnect regardless of window. */
  @Test
  void aPeerAheadStillReconnectsAsPeerAhead() {
    long ourTip = 4_410_133L;
    List<Long> tips = caughtUpPeers(ourTip, 17);
    tips.add(ourTip + 6); // a freshly-dialed peer on the live chain, 6 blocks ahead
    assertEquals(
        StallResponse.RECONNECT_PEER_AHEAD,
        MultiPeerFollower.stallResponse(ourTip, tips, 1),
        "a genuine fetch-stall (a peer ahead) reconnects immediately — no recovery regression");
  }
}
