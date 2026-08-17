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
 * Regression for #177 — the FOLLOW-STALL RECOVERY half, <b>after the peer-ahead-by-height
 * recalibration</b>. The first #177 fix keyed the fast watchdog on the frozen tip being far behind
 * WALL-CLOCK; on the low-density leios/magic-164 net (f=0.05, 1 s slots ⇒ 70-180 s block gaps) a
 * current head is legitimately 45+ slots behind wall-clock between EVERY normal block, so the
 * watchdog mis-fired on ordinary inter-block gaps and its {@code forceReconnectAll()} thrash WEDGED
 * the follow (the tip stuck at 3251978, falling ever-further behind, reconnecting every ~45 s
 * without recovery).
 *
 * <p><b>The recalibration.</b> The fast watchdog now fires only when a PEER is provably ahead BY
 * HEIGHT — the highest validated cross-peer candidate block number strictly exceeds bean's adopted
 * tip block number ({@link MultiPeerFollower#peerAheadByHeight}) — the same signal {@link
 * MultiPeerFollower#stallResponse} uses for {@link
 * MultiPeerFollower.StallResponse#RECONNECT_PEER_AHEAD}, just acted on faster ({@link
 * MultiPeerFollower#STALL_PEER_AHEAD_RECOVERY_MILLIS} ≈ 45 s vs the generic {@link
 * MultiPeerFollower#STALL_RECOVERY_MILLIS} 150 s). When no peer is ahead — the "network 0" state —
 * the frozen tip is a normal low-density gap and the watchdog does NOT fire, so it no longer
 * reconnect-thrashes.
 *
 * <p>This pins both the pure {@link MultiPeerFollower#peerAheadByHeight} predicate and the fast
 * watchdog's composed behaviour, mirroring how the follow loop drives it.
 */
final class Regression_177_follow_stall_peer_ahead_watchdog {

  // ── the pure "a peer is ahead of our frozen tip by height" predicate ──────────────────────────

  @Test
  void peerAheadByHeight_firesOnlyOnAStrictlyGreaterPeerBlock() {
    long ourBlock = 3_248_616L; // bean's frozen tip block number
    assertFalse(
        MultiPeerFollower.peerAheadByHeight(ourBlock, ourBlock),
        "the running-max peer height LEVEL with ours is the 'network 0' state — no peer is ahead");
    assertFalse(
        MultiPeerFollower.peerAheadByHeight(ourBlock, ourBlock - 5),
        "a peer BEHIND us is not ahead (we hold the better chain)");
    assertTrue(
        MultiPeerFollower.peerAheadByHeight(ourBlock, ourBlock + 1),
        "one block higher ⇒ a peer holds a chain we are not fetching");
    assertTrue(
        MultiPeerFollower.peerAheadByHeight(ourBlock, ourBlock + 150),
        "a peer far ahead ⇒ a genuine fetch/adopt stall");
  }

  @Test
  void peerAheadByHeight_unknownHeightsAreNeverAhead() {
    // No adopted tip yet, or no peer candidate yet ⇒ the fast path stays off (the generic 150 s
    // watchdog still backstops), and the MIN_VALUE guard also avoids a subtraction overflow.
    assertFalse(
        MultiPeerFollower.peerAheadByHeight(1_000L, Long.MIN_VALUE), "no peer candidate yet");
    assertFalse(MultiPeerFollower.peerAheadByHeight(Long.MIN_VALUE, 1_000L), "no adopted tip yet");
  }

  // ── the fast watchdog recovers a peer-ahead stall in bounded time (NOT 150 s) ──────────────────

  /** The loop's gate: peers present AND a peer is ahead of our (frozen) tip by height. */
  private static boolean gate(long ourBlock, long bestPeerBlock, boolean hasPeers) {
    return hasPeers && MultiPeerFollower.peerAheadByHeight(ourBlock, bestPeerBlock);
  }

  @Test
  void fastWatchdogFiresWellBeforeTheGeneric150sWindow() {
    // The window is bounded FAR below the generic 150 s backstop — the whole point of the fast
    // path.
    assertTrue(
        MultiPeerFollower.STALL_PEER_AHEAD_RECOVERY_MILLIS
            < MultiPeerFollower.STALL_RECOVERY_MILLIS,
        "the peer-ahead fast window must be shorter than the generic 150 s window");

    long tipVersion = 5L; // frozen tip
    long ourBlock = 3_248_616L;
    long peerBlock = ourBlock + 3; // a validated peer holds 3 blocks more — a genuine stall
    FollowStallWatchdog wd =
        new FollowStallWatchdog(MultiPeerFollower.STALL_PEER_AHEAD_RECOVERY_MILLIS, tipVersion, 0L);

    long win = MultiPeerFollower.STALL_PEER_AHEAD_RECOVERY_MILLIS;
    assertFalse(
        wd.stalled(tipVersion, gate(ourBlock, peerBlock, true), win / 2),
        "half the fast window in — not yet");
    assertFalse(
        wd.stalled(tipVersion, gate(ourBlock, peerBlock, true), win),
        "exactly the fast window — not yet");
    assertTrue(
        wd.stalled(tipVersion, gate(ourBlock, peerBlock, true), win + 1),
        "one ms past the fast window with a peer ahead by height ⇒ force reconnect");
    // …and this fired WAY before the generic watchdog even considers the tip stalled.
    assertTrue(
        win + 1 < MultiPeerFollower.STALL_RECOVERY_MILLIS,
        "recovery is bounded to the fast window, not the 150 s the stall used to sit frozen");
  }

  @Test
  void networkZeroFrozenTipNeverTripsTheFastPath() {
    // THE KEY FIX: a normal low-density inter-block gap (or preview/preprod following a live relay)
    // — the tip is frozen but NO peer is ahead (the running-max peer height is level with ours, the
    // "network 0" state). The fast path must NEVER fire, even after many generic windows, so it no
    // longer reconnect-thrashes on ordinary gaps and wedges the follow.
    long tipVersion = 5L;
    long ourBlock = 3_251_978L; // the live wedged tip
    long peerBlock = ourBlock; // network 0 — no peer surfaces a higher block during the gap
    FollowStallWatchdog wd =
        new FollowStallWatchdog(MultiPeerFollower.STALL_PEER_AHEAD_RECOVERY_MILLIS, tipVersion, 0L);
    assertFalse(
        wd.stalled(
            tipVersion,
            gate(ourBlock, peerBlock, true),
            10 * MultiPeerFollower.STALL_RECOVERY_MILLIS),
        "a frozen tip with no peer ahead never trips the fast reconnect — no more thrash on a"
            + " low-density inter-block gap");
  }

  @Test
  void tipAdvancingResetsTheFastWindow() {
    long ourBlock = 3_248_616L;
    long peerBlock = ourBlock + 300; // a peer stays ahead across both the old and the advanced tip
    FollowStallWatchdog wd =
        new FollowStallWatchdog(MultiPeerFollower.STALL_PEER_AHEAD_RECOVERY_MILLIS, 5L, 0L);
    long win = MultiPeerFollower.STALL_PEER_AHEAD_RECOVERY_MILLIS;
    assertFalse(wd.stalled(5L, gate(ourBlock, peerBlock, true), win - 5), "accumulating, not yet");
    // The follow adopted a run: the tip version advanced ⇒ the window resets even though a peer is
    // still (less) ahead.
    assertFalse(
        wd.stalled(6L, gate(ourBlock + 100, peerBlock, true), win + 5), "tip advanced ⇒ reset");
    // From the new baseline it needs another full fast window before firing again.
    assertTrue(
        wd.stalled(6L, gate(ourBlock + 100, peerBlock, true), win + 5 + win + 1),
        "fires again only after another full fast window from the reset");
  }
}
