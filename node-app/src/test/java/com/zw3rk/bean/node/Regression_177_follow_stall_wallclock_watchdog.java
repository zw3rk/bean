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
 * Regression for #177 — the FOLLOW-STALL RECOVERY half of the live leios (magic-164) follow-stall →
 * stale-forge orphan (2026-07-05, bundle cardano-bean-25716fe6b).
 *
 * <p><b>Why the #69/#136 watchdog missed the 150 s stall.</b> The generic {@link
 * FollowStallWatchdog} does not fire until {@link MultiPeerFollower#STALL_RECOVERY_MILLIS} (150 s),
 * and on the leios stall {@link MultiPeerFollower#stallResponse} classified it as a QUIET stall —
 * no candidate was "ahead" ({@code network 0}), because the candidate fragments froze WITH the
 * keepalive-masked ChainSync — so the first fire returned {@code PRESERVE_DIFFUSION} and did not
 * reconnect until the 2nd fire (~300 s). Meanwhile bean's tip sat frozen 150-385 s behind
 * wall-clock and forged stale.
 *
 * <p><b>The fix (#177).</b> A SECOND, faster watchdog fires only when the frozen tip is ALSO far
 * behind wall-clock — the disambiguating signal a keepalive-masked blind stall cannot hide: if
 * wall-clock has marched {@link MultiPeerFollower#STALL_BEHIND_WALLCLOCK_SLOTS} slots past our
 * frozen tip, the network's slots elapsed and blocks exist we are blind to, so it is ALWAYS a
 * reconnect (never a preserve), taken within {@link
 * MultiPeerFollower#STALL_WALLCLOCK_RECOVERY_MILLIS} (~45 s) rather than the 150-300 s the generic
 * path takes. A near-wall-clock frozen tip (a genuine quiet lull, or preview/preprod following a
 * live relay) does NOT trip it, so the #136 quiet-stall PRESERVE_DIFFUSION path is unregressed.
 *
 * <p>This pins both the pure {@link MultiPeerFollower#tipBehindWallClock} predicate and the fast
 * watchdog's composed behaviour, mirroring how the follow loop drives it.
 */
final class Regression_177_follow_stall_wallclock_watchdog {

  private static final long THRESH = MultiPeerFollower.STALL_BEHIND_WALLCLOCK_SLOTS; // 45

  // ── the pure "network moved past our frozen tip" predicate ────────────────────────────────────

  @Test
  void tipBehindWallClock_firesOnlyPastTheThreshold() {
    long tip = 3_248_616L; // bean's frozen tip
    assertFalse(
        MultiPeerFollower.tipBehindWallClock(tip, tip + THRESH, THRESH),
        "exactly the threshold behind is not yet 'the network moved on' (strict >)");
    assertTrue(
        MultiPeerFollower.tipBehindWallClock(tip, tip + THRESH + 1, THRESH),
        "one slot past the threshold ⇒ the network advanced past us");
    assertTrue(
        MultiPeerFollower.tipBehindWallClock(tip, tip + 150, THRESH),
        "the live 150-slot freeze is well past the threshold");
  }

  @Test
  void tipBehindWallClock_unknownSlotsAreNeverBehind() {
    // No wall-clock source (no genesis/snapshot) or no adopted tip ⇒ the fast path stays off, and
    // the MIN_VALUE guard also avoids a subtraction overflow.
    assertFalse(
        MultiPeerFollower.tipBehindWallClock(1_000L, Long.MIN_VALUE, THRESH),
        "no wall-clock source");
    assertFalse(
        MultiPeerFollower.tipBehindWallClock(Long.MIN_VALUE, 1_000L, THRESH), "no adopted tip yet");
  }

  // ── the fast watchdog recovers a wall-clock-behind stall in bounded time (NOT 150 s) ───────────

  /** The loop's gate: peers present AND our tip is far behind wall-clock. */
  private static boolean gate(long beanTip, long wallClock, boolean hasPeers) {
    return hasPeers && MultiPeerFollower.tipBehindWallClock(beanTip, wallClock, THRESH);
  }

  @Test
  void fastWatchdogFiresWellBeforeTheGeneric150sWindow() {
    // The window is bounded FAR below the generic 150 s backstop — the whole point of #177.
    assertTrue(
        MultiPeerFollower.STALL_WALLCLOCK_RECOVERY_MILLIS < MultiPeerFollower.STALL_RECOVERY_MILLIS,
        "the wall-clock fast window must be shorter than the generic 150 s window");

    long tipVersion = 5L; // frozen tip
    long frozenTip = 3_248_616L;
    long wall0 = frozenTip + 150; // 150 slots behind — deep in the live freeze
    FollowStallWatchdog wd =
        new FollowStallWatchdog(MultiPeerFollower.STALL_WALLCLOCK_RECOVERY_MILLIS, tipVersion, 0L);

    long win = MultiPeerFollower.STALL_WALLCLOCK_RECOVERY_MILLIS;
    assertFalse(
        wd.stalled(tipVersion, gate(frozenTip, wall0, true), win / 2),
        "half the fast window in — not yet");
    assertFalse(
        wd.stalled(tipVersion, gate(frozenTip, wall0, true), win),
        "exactly the fast window — not yet");
    assertTrue(
        wd.stalled(tipVersion, gate(frozenTip, wall0, true), win + 1),
        "one ms past the fast window with a wall-clock-behind frozen tip ⇒ force reconnect");
    // …and this fired WAY before the generic watchdog even considers the tip stalled.
    assertTrue(
        win + 1 < MultiPeerFollower.STALL_RECOVERY_MILLIS,
        "recovery is bounded to the fast window, not the 150 s the stall used to sit frozen");
  }

  @Test
  void nearWallClockFrozenTipDoesNotTripTheFastPath() {
    // A genuine quiet lull (or preview/preprod following a live relay): the tip is frozen but stays
    // NEAR wall-clock, so the fast path never fires — the #136 quiet-stall PRESERVE_DIFFUSION path
    // is
    // left to govern, unregressed.
    long tipVersion = 5L;
    long tip = 4_410_133L;
    long nearWall = tip + 3; // only 3 slots behind — a healthy/quiet tip, not the network moving on
    FollowStallWatchdog wd =
        new FollowStallWatchdog(MultiPeerFollower.STALL_WALLCLOCK_RECOVERY_MILLIS, tipVersion, 0L);
    assertFalse(
        wd.stalled(
            tipVersion, gate(tip, nearWall, true), 10 * MultiPeerFollower.STALL_RECOVERY_MILLIS),
        "a near-wall-clock frozen tip never trips the fast wall-clock reconnect (no regression)");
  }

  @Test
  void tipAdvancingResetsTheFastWindow() {
    long frozenTip = 3_248_616L;
    long wall = frozenTip + 300; // both the old and the advanced tip stay behind wall-clock
    FollowStallWatchdog wd =
        new FollowStallWatchdog(MultiPeerFollower.STALL_WALLCLOCK_RECOVERY_MILLIS, 5L, 0L);
    long win = MultiPeerFollower.STALL_WALLCLOCK_RECOVERY_MILLIS;
    assertFalse(wd.stalled(5L, gate(frozenTip, wall, true), win - 5), "accumulating, not yet");
    // The follow adopted a run: the tip version advanced ⇒ the window resets even though the new
    // tip
    // is still (less) behind wall-clock.
    assertFalse(wd.stalled(6L, gate(frozenTip + 100, wall, true), win + 5), "tip advanced ⇒ reset");
    // From the new baseline it needs another full fast window before firing again.
    assertTrue(
        wd.stalled(6L, gate(frozenTip + 100, wall, true), win + 5 + win + 1),
        "fires again only after another full fast window from the reset");
  }
}
