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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression for <b>BEAN-ADR-20260817-20</b>: wall-clock arithmetic on the watchdog path.
 *
 * <p><b>Verified.</b> Every watchdog window was measured with {@code System.currentTimeMillis()};
 * there was no {@code nanoTime} anywhere on that path. Pre-existing for a bare timer, but {@code
 * livenessCorroborated} turns the elapsed value into a statistical claim about the network — {@code
 * blindRecoveryWarranted(f × frozenSeconds)} — so a clock step becomes evidence. A forward step of
 * ≥ 240 s with a non-empty mempool makes that predicate true and sheds tx-diffusion over a stall that
 * never happened; a backward step disarms both the 75 s #23 window and the 150 s stall watchdog for
 * its duration. This repository has already lost an epoch's block to wall-clock gating (#201).
 *
 * <p><b>Scope of the fix.</b> The four tip-freeze windows (#69/#136, #177, #23, #28) are driven
 * entirely from the follow loop, so they move to {@link MultiPeerFollower#watchdogNowMillis} as one
 * piece. The partition watch and {@code AdoptStuckWatchdog} deliberately do not: their stamps are
 * written from the peer threads and {@code NetworkDeliveryStamp.atMillis} is read by {@code
 * ForgeSyncGate.aheadOnPrivateFork} against a caller-supplied wall-clock now, so that clock is a
 * forge-veto contract that has to move in one piece with its own tests.
 *
 * <p><b>What these tests can and cannot pin.</b> The tick methods take the clock as a parameter (so
 * the existing suites can drive synthetic time), which means the choice of SOURCE lives in {@code
 * follow()} and is not reachable from a unit test. So the source itself is pinned directly, and the
 * consequence is pinned differentially: the same freeze fed as a stepped wall-clock series versus a
 * monotonic one, with only the former manufacturing a stall.
 */
final class Regression_ADR20_watchdog_windows_are_monotonic {

  /** Live mainnet density: f = 0.05 on 1 s slots. */
  private static final double MAINNET_F = 0.05;

  /** The live health-tick cadence. */
  private static final long TICK = 4_000L;

  // ── the source ─────────────────────────────────────────────────────────────

  /**
   * THE FIX, pinned at the source: the watchdog clock is on {@code System.nanoTime}'s timeline, not
   * the wall clock's. Bracketing proves provenance — a {@code currentTimeMillis}-derived value cannot
   * land between two {@code nanoTime} reads, since the two timelines share no origin.
   */
  @Test
  void theWatchdogClockIsReadFromNanoTimeNotTheWallClock() {
    long before = System.nanoTime() / 1_000_000L;
    long watchdog = MultiPeerFollower.watchdogNowMillis();
    long after = System.nanoTime() / 1_000_000L;
    assertTrue(
        before <= watchdog && watchdog <= after,
        "the watchdog clock must come from the nanoTime timeline: "
            + before
            + " <= "
            + watchdog
            + " <= "
            + after);
  }

  /** It is non-decreasing by contract — the property the windows depend on and the wall clock lacks. */
  @Test
  @Timeout(30)
  void theWatchdogClockNeverGoesBackwards() {
    long previous = MultiPeerFollower.watchdogNowMillis();
    for (int i = 0; i < 200_000; i++) {
      long next = MultiPeerFollower.watchdogNowMillis();
      assertTrue(next >= previous, "the watchdog clock stepped backwards: " + next + " < " + previous);
      previous = next;
    }
  }

  // ── the consequence, differentially ────────────────────────────────────────

  /**
   * THE DEFECT (the negative case, expressed as data): a producer sitting in an ordinary 60 s gap with
   * a busy mempool and no peer ahead. Fed a wall-clock series containing a +240 s forward NTP step, the
   * gate declares a 240 s consensus stall and sheds. Fed the monotonic series for the identical
   * physical event, it stays silent — because no such time passed.
   */
  @Test
  void aForwardClockStepMustNotManufactureAStall() {
    // The physical event: 60 s of frozen tip, mempool busy, no peer ever ahead.
    long[] monotonic = {0, TICK, 2 * TICK, 3 * TICK, 4 * TICK, 5 * TICK, 60_000L};
    // The same event as the wall clock saw it: ntpd steps +240 s midway through.
    long step = 240_000L;
    long[] wallClock = {0, TICK, 2 * TICK, 3 * TICK + step, 4 * TICK + step, 5 * TICK + step, 60_000L + step};

    LivenessWatchdog stepped = new LivenessWatchdog(75_000L, 5L, wallClock[0]);
    int steppedFires = 0;
    for (int i = 1; i < wallClock.length; i++) {
      if (stepped.stalled(
          5L,
          true,
          MultiPeerFollower.livenessCorroborated(
              false, stepped.stalledForMillis(wallClock[i]), MAINNET_F),
          wallClock[i])) {
        steppedFires++;
      }
    }
    assertTrue(
        steppedFires >= 1,
        "on the stepped wall-clock series the gate declares a stall that never happened");

    LivenessWatchdog monotonicWd = new LivenessWatchdog(75_000L, 5L, monotonic[0]);
    int monotonicFires = 0;
    for (int i = 1; i < monotonic.length; i++) {
      if (monotonicWd.stalled(
          5L,
          true,
          MultiPeerFollower.livenessCorroborated(
              false, monotonicWd.stalledForMillis(monotonic[i]), MAINNET_F),
          monotonic[i])) {
        monotonicFires++;
      }
    }
    assertEquals(
        0,
        monotonicFires,
        "the monotonic clock measures the 60 s that actually elapsed, so nothing fires (the stepped"
            + " series fired "
            + steppedFires
            + "×)");
  }

  /**
   * The mirror image: a BACKWARD step silently disarms the watchdog. A genuine 244 s freeze must still
   * be detected — which it is on a monotonic clock, and is not once the wall clock jumps back.
   */
  @Test
  void aBackwardClockStepMustNotDisarmTheBackstop() {
    long back = 300_000L;
    LivenessWatchdog disarmed = new LivenessWatchdog(75_000L, 5L, 0L);
    boolean disarmedFired = false;
    for (long t = TICK; t <= 244_000L; t += TICK) {
      long wall = t - back; // ntpd stepped the clock back before the freeze began
      if (disarmed.stalled(
          5L,
          true,
          MultiPeerFollower.livenessCorroborated(
              false, disarmed.stalledForMillis(wall), MAINNET_F),
          wall)) {
        disarmedFired = true;
      }
    }
    assertFalse(
        disarmedFired, "a backward step hides a genuine 244 s freeze from the never-wedge backstop");

    LivenessWatchdog healthy = new LivenessWatchdog(75_000L, 5L, 0L);
    boolean healthyFired = false;
    for (long t = TICK; t <= 244_000L; t += TICK) {
      if (healthy.stalled(
          5L,
          true,
          MultiPeerFollower.livenessCorroborated(
              false, healthy.stalledForMillis(t), MAINNET_F),
          t)) {
        healthyFired = true;
      }
    }
    assertTrue(healthyFired, "on a monotonic clock the same genuine freeze IS detected at 240 s");
  }

  // ── the positive: an ordinary quiet gap is unaffected by the change ────────

  /**
   * THE CASE THAT MATTERS: the clock change must not make anything more sensitive. An undisturbed
   * ordinary gap behaves identically on either clock, because a monotonic reading and an unstepped
   * wall-clock reading differ only by a constant offset and the windows are differences.
   */
  @Test
  void anUndisturbedOrdinaryGapBehavesIdenticallyOnEitherClock() {
    long wallOrigin = 1_755_000_000_000L; // a plausible epoch-millis reading
    long monoOrigin = 12_345_678L; // a plausible nanoTime-derived reading
    LivenessWatchdog onWall = new LivenessWatchdog(75_000L, 5L, wallOrigin);
    LivenessWatchdog onMono = new LivenessWatchdog(75_000L, 5L, monoOrigin);
    for (long t = TICK; t <= 236_000L; t += TICK) {
      boolean wallFired =
          onWall.stalled(
              5L,
              true,
              MultiPeerFollower.livenessCorroborated(
                  false, onWall.stalledForMillis(wallOrigin + t), MAINNET_F),
              wallOrigin + t);
      boolean monoFired =
          onMono.stalled(
              5L,
              true,
              MultiPeerFollower.livenessCorroborated(
                  false, onMono.stalledForMillis(monoOrigin + t), MAINNET_F),
              monoOrigin + t);
      assertEquals(wallFired, monoFired, "the two clocks must agree at +" + t + "ms");
      assertFalse(monoFired, "and an ordinary gap below 240 s fires on neither");
    }
  }
}
