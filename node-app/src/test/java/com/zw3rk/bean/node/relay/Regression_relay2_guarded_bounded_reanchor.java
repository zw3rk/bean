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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression (review RELAY-2 — SW-1b directed recovery follow is unguarded and pins {@code
 * reanchorInFlight}): {@code RelaySwarm.reanchorToLeader} ran {@code followOnce} with NO stall
 * guard (unlike every normal per-peer follow) and held {@code reanchorInFlight=true} for the
 * follow's entire life. If the recovery follow wedged keepalive-alive (the exact SW-1b freeze
 * class) it never returned, so every later watchdog tick bailed at the CAS — the machine frozen
 * stale with its only self-recovery lever disabled (recoverable only by a {@code fly machine
 * restart}); and a healthy recovery follow parked at the leader tip forever, duplicating the
 * reconciled follower.
 *
 * <p>The fix runs the recovery follow through {@link RelaySwarm#guardedBoundedReanchor}: the same
 * SW-1L {@link SwarmFollowStallGuard} the normal path uses PLUS a bounded lifetime (return once
 * within {@code lagMargin} of the leader). These cases drive that real helper with an injected
 * follow — a wedged one (never stamps a tip, loops until interrupted) and a healthy one (advances
 * the window tip to the leader) — asserting neither pins {@code reanchorInFlight}.
 */
final class Regression_relay2_guarded_bounded_reanchor {

  private static final long LAG_MARGIN = 3;
  private static final long LEADER_BLOCK_NO = 100;

  @Test
  @Timeout(30)
  void aWedgedRecoveryFollowIsTornDownByTheGuardAndReleasesInFlight() throws Exception {
    AtomicBoolean inFlight = new AtomicBoolean(true); // set by the CAS in reanchorToLeader
    AtomicBoolean running = new AtomicBoolean(true);
    CountDownLatch followStarted = new CountDownLatch(1);
    AtomicBoolean followInterrupted = new AtomicBoolean(false);

    Thread reanchor =
        Thread.ofVirtual()
            .name("test-reanchor")
            .start(
                () ->
                    RelaySwarm.guardedBoundedReanchor(
                        LEADER_BLOCK_NO,
                        () ->
                            0L, // our window never advances — a genuine wedge, never within margin
                        LAG_MARGIN,
                        100_000_000L, // 100 ms stall deadline (fast, real-clock)
                        10L, // guard poll
                        running::get,
                        System::nanoTime,
                        inFlight,
                        (boundedRunning, observeTip) -> {
                          followStarted.countDown();
                          // The wedge: never stamps an observed tip (keepalive-alive, ChainSync
                          // frozen), so the stall guard must interrupt this thread to end it.
                          while (boundedRunning.getAsBoolean()) {
                            try {
                              Thread.sleep(20);
                            } catch (InterruptedException e) {
                              followInterrupted.set(true);
                              throw new RuntimeException("wedged read interrupted by the guard", e);
                            }
                          }
                        }));

    assertTrue(followStarted.await(5, TimeUnit.SECONDS), "the recovery follow started");
    reanchor.join(10_000);

    // GATE: without the guard the wedged follow loops forever (the window never catches up so the
    // bounded gate stays true), pinning reanchorInFlight — the frozen-stale machine.
    assertFalse(reanchor.isAlive(), "the stall guard tore the wedged recovery follow down");
    assertTrue(followInterrupted.get(), "the wedge was interrupted (not left parked)");
    assertFalse(inFlight.get(), "reanchorInFlight is released after the guarded teardown");
  }

  @Test
  @Timeout(30)
  void aHealthyRecoveryFollowReturnsWithinTheMarginInsteadOfParkingForever() throws Exception {
    AtomicBoolean inFlight = new AtomicBoolean(true);
    AtomicBoolean running = new AtomicBoolean(true);
    AtomicLong windowTip = new AtomicLong(0);

    Thread reanchor =
        Thread.ofVirtual()
            .name("test-reanchor-healthy")
            .start(
                () ->
                    RelaySwarm.guardedBoundedReanchor(
                        LEADER_BLOCK_NO,
                        windowTip::get,
                        LAG_MARGIN,
                        // a generous deadline: the follow IS advancing, so no teardown fires
                        60_000_000_000L,
                        10L,
                        running::get,
                        System::nanoTime,
                        inFlight,
                        (boundedRunning, observeTip) -> {
                          // A healthy catch-up: advance our window tip toward the leader while the
                          // bounded gate holds; it must go false at LEADER_BLOCK_NO - LAG_MARGIN.
                          long n = 0;
                          while (boundedRunning.getAsBoolean()) {
                            n = Math.min(LEADER_BLOCK_NO, n + 5);
                            windowTip.set(n);
                            observeTip.accept(n);
                            try {
                              Thread.sleep(5);
                            } catch (InterruptedException e) {
                              throw new RuntimeException(e);
                            }
                          }
                        }));

    reanchor.join(10_000);

    // GATE: an unbounded follow (running-gate only) would loop forever (parked at the leader tip);
    // the bounded lifetime returns it once within the margin.
    assertFalse(reanchor.isAlive(), "a healthy recovery follow returns once within the margin");
    assertFalse(inFlight.get(), "reanchorInFlight is released after a healthy return");
    assertTrue(
        LEADER_BLOCK_NO - windowTip.get() <= LAG_MARGIN,
        "the recovery follow caught up to within lagMargin (tip=" + windowTip.get() + ")");
  }
}
