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
 * The <b>adopt-stuck watchdog</b> — the "peers-advance-while-we-cannot-adopt" failure class.
 * Distinct from {@link FollowStallWatchdog} (a delivery drought / keepalive-masked ChainSync stall)
 * and the partition watchdog (zero network deliveries while our own forges advance): here peers ARE
 * offering a strictly longer chain, but bean cannot ADOPT it (a body-hash VERIFY-FAIL /
 * CANNOT_FETCH), so the adopted tip freezes while the peers advance. The pre-existing watchdogs
 * never surfaced this — the live leios producer stranded ~223 blocks behind with the partition
 * watchdog reporting ZERO fires.
 *
 * <p>This is a small pure state machine (no clock, no I/O): the follow loop drives it every health
 * tick with the {@code ChainDb.tipVersion()}, the peer's lead in blocks ({@code bestPeerBlockNo −
 * ourTipBlockNo}), whether the last adopt attempt was a fetch/verify failure, and wall-clock
 * millis. It fires once the (peer-meaningfully-ahead + adopt-failing) condition has persisted
 * longer than the window WITHOUT our adopted tip advancing.
 */
final class AdoptStuckWatchdogTest {

  private static final long WINDOW = 120_000; // 2 min sustained-stuck window for the tests
  private static final long LEAD =
      3; // a peer must be ≥3 blocks ahead to count as meaningfully ahead

  @Test
  void firesWhenPeerAheadAndFailingPastTheWindow() {
    AdoptStuckWatchdog wd = new AdoptStuckWatchdog(WINDOW, LEAD, 5L, 0L);
    assertFalse(wd.stuck(5L, 10, true, 60_000L), "60s frozen — within the window");
    assertFalse(wd.stuck(5L, 10, true, 120_000L), "exactly the window — not yet");
    assertTrue(
        wd.stuck(5L, 10, true, 120_001L),
        "one ms past the window with a peer +10 ahead and adopt failing ⇒ adopt-stuck");
  }

  @Test
  void tipAdvanceResetsTheWindow_healthyCatchUpNeverFires() {
    // GUARDRAIL: while our adopted tip keeps advancing (tipVersion changes) we are healthily
    // catching up — never an adopt-stuck, even if a peer is still ahead by height.
    AdoptStuckWatchdog wd = new AdoptStuckWatchdog(WINDOW, LEAD, 5L, 0L);
    assertFalse(wd.stuck(5L, 10, true, 100_000L), "no progress yet");
    assertFalse(wd.stuck(6L, 10, true, 110_000L), "tip advanced 5→6 (we ARE adopting) ⇒ reset");
    assertFalse(wd.stuck(6L, 10, true, 200_000L), "90s since the reset — within the window again");
    assertFalse(wd.stuck(7L, 10, true, 205_000L), "advanced again ⇒ reset again, still no fire");
  }

  @Test
  void noPeerAhead_neverFires_partitionOwnsThatClass() {
    // GUARDRAIL: a delivery drought (no validated candidate ahead) is the PARTITION watchdog's
    // class, not this one — the two must never mask each other. Long.MIN_VALUE lead = unknown.
    AdoptStuckWatchdog wd = new AdoptStuckWatchdog(WINDOW, LEAD, 5L, 0L);
    assertFalse(
        wd.stuck(5L, Long.MIN_VALUE, true, 1_000_000L), "no candidate ahead ⇒ never adopt-stuck");
    assertFalse(wd.stuck(5L, 0, true, 1_000_000L), "peers level with us ⇒ never adopt-stuck");
  }

  @Test
  void notFailing_neverFires() {
    // GUARDRAIL: a peer ahead + a frozen tip, but the last adopt outcome is NOT a fetch/verify
    // failure (e.g. a correctly-rejected >k deep fork, or a legit within-k rollback we handled) ⇒
    // adoptFailing=false ⇒ no fire. Only a genuine "we tried and could not adopt" alarms.
    AdoptStuckWatchdog wd = new AdoptStuckWatchdog(WINDOW, LEAD, 5L, 0L);
    assertFalse(wd.stuck(5L, 50, false, 1_000_000L), "not a CANNOT_FETCH/verify class ⇒ no fire");
  }

  @Test
  void leadBelowThreshold_neverFires() {
    // GUARDRAIL: a peer only marginally ahead (one header racing adoption) must not alarm.
    AdoptStuckWatchdog wd = new AdoptStuckWatchdog(WINDOW, LEAD, 5L, 0L);
    assertFalse(wd.stuck(5L, 2, true, 1_000_000L), "peer only +2 (< threshold 3) ⇒ no fire");
  }

  @Test
  void conditionMustPersist_transientDoesNotFire() {
    // A transient stuck that clears (a slow fetch that then succeeds) resets the window — only a
    // SUSTAINED peer-ahead-and-failing run fires.
    AdoptStuckWatchdog wd = new AdoptStuckWatchdog(WINDOW, LEAD, 5L, 0L);
    assertFalse(wd.stuck(5L, 10, true, 100_000L), "building");
    assertFalse(wd.stuck(5L, 10, false, 110_000L), "adopt no longer failing ⇒ window resets");
    assertFalse(wd.stuck(5L, 10, true, 210_000L), "only 100s of sustained stuck since the reset");
    assertTrue(wd.stuck(5L, 10, true, 230_001L), "…now a full window of sustained stuck ⇒ fire");
  }

  @Test
  void doesNotHammer_atMostOncePerWindow() {
    AdoptStuckWatchdog wd = new AdoptStuckWatchdog(WINDOW, LEAD, 5L, 0L);
    assertTrue(wd.stuck(5L, 10, true, 120_001L), "first fire past the window");
    assertFalse(wd.stuck(5L, 10, true, 180_000L), "does not refire within the window (re-armed)");
    assertTrue(wd.stuck(5L, 10, true, 240_002L), "fires again only after another full window");
    assertTrue(
        wd.stuckForMillis(240_002L) >= 240_000L,
        "stuckForMillis reports the TOTAL freeze (for the alarm), not time since the last fire");
  }
}
