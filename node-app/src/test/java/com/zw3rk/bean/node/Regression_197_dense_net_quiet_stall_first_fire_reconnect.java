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
 * Regression for #197 — the Cause-B follow-stall response gap (2026-07-17 RCA,
 * lode/research/consensus/follow-stall-all-peers-wedge.md). The live preview/preprod producers
 * freeze for 1–6.5 min every ~10–20 min: ALL followed peers' ChainSync goes silent within ~120 ms
 * of the same instant (thread dump: every consume thread parked in {@code receiveNext}; mux
 * counters: zero cs SDUs for the whole stall) while keepalives stay alive — so the #69 watchdog
 * fires, but {@code stallResponse} sees no validated candidate ahead (the peer-tip evidence froze
 * WITH the stall) and classifies a hard wedge as a "quiet network": PRESERVE_DIFFUSION for the
 * first window, escalating only on the second (~300 s blind). A leader slot inside that window
 * forges on the stale tip → born-orphan (~24 pp of preprod's landing gap, ~15 pp of preview's).
 *
 * <p><b>The evidence the response was ignoring:</b> on an f=0.05 / 1 s-slot network the stall
 * window (150 s) carries an expectation of ~7.5 blocks, so a genuinely quiet 150 s has probability
 * (1−f)^150 ≈ 0.05% — a frozen tip there is a wedge, not quiet. The fix threads the network
 * density into the response: when zero observed blocks over the stall window is statistically
 * implausible, a no-peer-ahead stall escalates to the (proven-effective: 982+2515/100% recovery)
 * blunt reconnect on the FIRST fire, halving the blind window. A sparse / unknown-density net
 * keeps the #136 preserve-first behaviour — the #177 lesson (a wall-clock trigger mis-firing on
 * ordinary inter-block gaps) stays honoured: this changes only the RESPONSE once the 150 s
 * watchdog has already fired, never the trigger.
 */
final class Regression_197_dense_net_quiet_stall_first_fire_reconnect {

  /** The live preview/preprod/leios density: f=0.05, 1 s slots, 150 s stall window. */
  private static final double DENSE_EXPECTED_BLOCKS = 0.05 * 150; // 7.5 ⇒ P(quiet) ≈ 0.05%

  private static List<Long> caughtUpPeers(long ourTip, int n) {
    List<Long> tips = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      tips.add(ourTip); // every peer's candidate froze WITH the stall — nobody looks ahead
    }
    return tips;
  }

  /**
   * The live stall shape (worked example: preview block 4477539 frozen ≥150 s while the network
   * forged 4477540..4477549): first watchdog fire, no candidate ahead, dense net ⇒ reconnect NOW.
   */
  @Test
  void denseNetQuietStallReconnectsOnFirstFire() {
    long ourTip = 4_477_539L;
    assertEquals(
        StallResponse.RECONNECT_ESCALATED,
        MultiPeerFollower.stallResponse(
            ourTip, caughtUpPeers(ourTip, 20), 1, DENSE_EXPECTED_BLOCKS),
        "a ≥150s frozen tip on a dense net cannot be a quiet network (P≈0.05%) — the response"
            + " must take the proven blunt reconnect on the FIRST fire, not preserve for 300s");
  }

  /**
   * Unknown density (the default-wired 0.0 — e.g. a bare test follower) keeps the #136 behaviour
   * bit-for-bit: preserve the first window, escalate from the second.
   */
  @Test
  void unknownDensityKeepsPreserveFirstWindow() {
    long ourTip = 4_477_539L;
    assertEquals(
        StallResponse.PRESERVE_DIFFUSION,
        MultiPeerFollower.stallResponse(ourTip, caughtUpPeers(ourTip, 20), 1, 0.0),
        "without density evidence the quiet-network hypothesis stands — #136 preserve-first");
    assertEquals(
        StallResponse.RECONNECT_ESCALATED,
        MultiPeerFollower.stallResponse(ourTip, caughtUpPeers(ourTip, 20), 2, 0.0),
        "and the #136 never-wedge escalation from the second window is unchanged");
  }

  /**
   * A sparse net (expected blocks under the implausibility bar) keeps preserve-first: a 150 s
   * frozen tip IS a plausible quiet stretch there — the #177 anti-thrash lesson.
   */
  @Test
  void sparseNetKeepsPreserveFirstWindow() {
    long ourTip = 1_000L;
    assertEquals(
        StallResponse.PRESERVE_DIFFUSION,
        MultiPeerFollower.stallResponse(ourTip, caughtUpPeers(ourTip, 8), 1, 3.0),
        "3 expected blocks ⇒ P(quiet) ≈ 5% — plausible quiet, preserve diffusion first");
  }

  /** A validated candidate ahead stays the strongest signal — unchanged by density. */
  @Test
  void peerAheadStillWinsRegardlessOfDensity() {
    long ourTip = 4_477_539L;
    List<Long> tips = caughtUpPeers(ourTip, 19);
    tips.add(ourTip + 3);
    assertEquals(
        StallResponse.RECONNECT_PEER_AHEAD,
        MultiPeerFollower.stallResponse(ourTip, tips, 1, DENSE_EXPECTED_BLOCKS),
        "a peer provably ahead reconnects as PEER_AHEAD exactly as before");
  }

  /** The pure implausibility predicate: ≥7 expected blocks ⇒ zero observed is a wedge. */
  @Test
  void quietImplausibilityThreshold() {
    assertTrue(
        MultiPeerFollower.quietWindowImplausible(DENSE_EXPECTED_BLOCKS),
        "7.5 expected blocks with zero observed ⇒ implausible quiet (P ≈ 0.05%)");
    assertFalse(
        MultiPeerFollower.quietWindowImplausible(3.0),
        "3 expected blocks ⇒ P(quiet) ≈ 5% — plausible; never blunt-reconnect on it");
    assertFalse(
        MultiPeerFollower.quietWindowImplausible(0.0),
        "unknown density is never evidence of a wedge");
  }

  /**
   * NEGATIVE (the #177 anti-thrash gate, restated for this fix): ordinary quiet — tens of seconds
   * without a block, routine at f=0.05 — must not fire the watchdog at all. The density evidence
   * changes only the RESPONSE after the 150 s window has elapsed, never the trigger.
   */
  @Test
  void ordinaryQuietGapsBelowTheWindowNeverFire() {
    FollowStallWatchdog watchdog = new FollowStallWatchdog(150_000, 1L, 0L);
    // 149 s of frozen tip with peers present: one tick per second, no fire.
    for (long t = 1_000; t <= 149_000; t += 1_000) {
      assertFalse(
          watchdog.stalled(1L, true, t),
          "a frozen tip below the stall window must never fire (normal inter-block quiet)");
    }
    // The window elapsing is what fires — the response policy then decides (tested above).
    assertTrue(watchdog.stalled(1L, true, 151_000));
  }

  /**
   * Config plumbing: the density is wired once (immutable), defaults to 0.0 (unknown — preserves
   * the exact pre-#197 behaviour), and normalises a negative input to 0.0.
   */
  @Test
  void configCarriesDensityWithSafeDefaults() {
    assertEquals(0.0, MultiPeerConfig.defaults().activeSlotsPerSecond());
    assertEquals(
        0.05, MultiPeerConfig.builder().activeSlotsPerSecond(0.05).build().activeSlotsPerSecond());
    assertEquals(
        0.0,
        MultiPeerConfig.builder().activeSlotsPerSecond(-1.0).build().activeSlotsPerSecond(),
        "a negative density is nonsense — normalise to unknown");
  }
}
