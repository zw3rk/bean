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
 * Regression for FOLLOW-4 (2026-07-13 deep review §A) — the fast peer-ahead watchdog must require
 * peer-ahead to PERSIST across two consecutive ticks before it fires {@code forceReconnectAll()}.
 *
 * <p><b>The bug.</b> The #177 watchdog measured "tip frozen ≥45 s" (a window) but sampled "peer
 * ahead" INSTANTANEOUSLY. Once the frozen window had elapsed, a single tick landing in the
 * header-arrived-but-not-yet-adopted gap (~0.1-1 s, far shorter than the 4 s tick) fired {@code
 * forceReconnectAll()} — tearing down every follow session (and its outbound N2nDuplex diffusion
 * bundle) exactly during the height race. Order 10-100 spurious fleet-wide reconnects/day on
 * preview; worse on leios where 70-180 s gaps are the norm.
 *
 * <p><b>The fix.</b> {@link MultiPeerFollower#peerAheadPersisted} gates the fire on peer-ahead being
 * true on the PREVIOUS tick too — so a one-tick transient (shorter than a HEALTH_TICK_MILLIS) can
 * never trigger the blunt reconnect, while a genuine sustained peer-ahead still fires (~one extra
 * tick later). This pins both the pure predicate and its composition with the {@link
 * FollowStallWatchdog}, mirroring how the reconcile loop drives it.
 */
final class Regression_follow4_peer_ahead_must_persist {

  @Test
  void peerAheadPersisted_requiresTwoConsecutiveTicks() {
    assertFalse(
        MultiPeerFollower.peerAheadPersisted(true, false),
        "a peer ahead for the FIRST time this tick has not persisted — a one-tick transient");
    assertTrue(
        MultiPeerFollower.peerAheadPersisted(true, true),
        "a peer ahead on this tick AND the previous ⇒ persisted — a genuine sustained peer-ahead");
    assertFalse(
        MultiPeerFollower.peerAheadPersisted(false, true),
        "the transient cleared this tick — no fire");
    assertFalse(
        MultiPeerFollower.peerAheadPersisted(false, false), "no peer ahead at all — no fire");
  }

  /**
   * THE KEY FIX: a peer that becomes ahead for exactly ONE tick (a header arrived but is not yet
   * adopted) must NOT fire the fast reconnect, even after the frozen window has fully elapsed.
   */
  @Test
  void aOneTickTransientPeerAheadNeverFiresTheFastReconnect() {
    long win = MultiPeerFollower.STALL_PEER_AHEAD_RECOVERY_MILLIS;
    FollowStallWatchdog wd = new FollowStallWatchdog(win, 5L, 0L);

    // The frozen window has elapsed; a peer flashes "ahead" for exactly this one tick (prev=false).
    boolean prevAhead = false;
    boolean nowAhead = true;
    boolean persisted = MultiPeerFollower.peerAheadPersisted(nowAhead, prevAhead);
    assertFalse(
        wd.stalled(5L, /* hasPeers= */ true && persisted, win + 1),
        "a one-tick-transient peer-ahead must NOT fire forceReconnectAll (FOLLOW-4)");

    // Next tick the transient has cleared (nowAhead=false) — still no fire.
    prevAhead = nowAhead;
    nowAhead = false;
    persisted = MultiPeerFollower.peerAheadPersisted(nowAhead, prevAhead);
    assertFalse(
        wd.stalled(5L, true && persisted, 3 * win),
        "the transient cleared — the follow keeps its sessions (no diffusion teardown)");
  }

  /** A genuinely sustained peer-ahead (≥2 consecutive ticks) still fires once past the window. */
  @Test
  void aSustainedPeerAheadStillFiresAfterTheWindow() {
    long win = MultiPeerFollower.STALL_PEER_AHEAD_RECOVERY_MILLIS;
    FollowStallWatchdog wd = new FollowStallWatchdog(win, 5L, 0L);

    // Tick 1: a peer becomes ahead (prev=false ⇒ not persisted yet) — half a window in, no fire.
    boolean prevAhead = false;
    boolean nowAhead = true;
    boolean persisted = MultiPeerFollower.peerAheadPersisted(nowAhead, prevAhead);
    assertFalse(wd.stalled(5L, true && persisted, win / 2), "first ahead tick — not persisted yet");

    // Tick 2: still ahead (prev=true ⇒ persisted) and past the window ⇒ fire.
    //
    // The clock reads win/2 + win + 1, not win + 1. The gate was FALSE at tick 1 (one ahead
    // sample is not yet persisted), and a false gate RESTARTS the window rather than merely
    // masking the fire — so the window runs from win/2, when the gate rose, and a full window
    // past that is win/2 + win. Asserting a fire at win + 1 would demand that time banked while
    // the gate was false still count toward it, which is the A-MED-06 mis-fire itself: window
    // time accrued during an ordinary quiet gap, spent the instant a peer briefly goes ahead, on
    // the blunt forceReconnectAll that tears down every diffusion duplex. It is also not
    // evidence — a tip freeze while nobody was ahead says nothing about our ability to fetch.
    // The property this test names is unchanged and still enforced: a genuinely sustained
    // peer-ahead does fire once a full window has passed.
    prevAhead = nowAhead; // true
    persisted = MultiPeerFollower.peerAheadPersisted(nowAhead, prevAhead);
    assertTrue(
        wd.stalled(5L, true && persisted, win / 2 + win + 1),
        "a peer ahead for two consecutive ticks past the window ⇒ force reconnect (FOLLOW-4)");
  }
}
