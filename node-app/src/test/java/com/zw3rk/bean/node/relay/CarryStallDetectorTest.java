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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link CarryStallDetector} — the pure carry-progress judgement behind the relay's
 * producer-follow watchdog (#155). Time and the observed tip are injected, so the accept-side of
 * the self-recovery gate is asserted with no threads, sockets, or wall-clock sleeps.
 */
final class CarryStallDetectorTest {

  private static final long DEADLINE_NANOS = 1_000_000_000L; // 1 s

  // ---- positive: a followed tip that keeps advancing is NEVER judged stalled ------------------

  @Test
  void aFreshDetectorIsNotStalled() {
    CarryStallDetector d = new CarryStallDetector(DEADLINE_NANOS, 0L);
    // The first observation only establishes the baseline — never an immediate reap.
    assertFalse(d.stalled(100L, 0L), "the first tip observation seeds the baseline, never stalls");
  }

  @Test
  void anAdvancingTipResetsTheStallTimerEveryObservation() {
    CarryStallDetector d = new CarryStallDetector(DEADLINE_NANOS, 0L);
    assertFalse(d.stalled(100L, 0L));
    // Each advance is well past the deadline apart, but the advance itself resets the timer.
    assertFalse(d.stalled(101L, 5_000_000_000L), "an advance resets the timer, so no stall");
    assertFalse(d.stalled(102L, 10_000_000_000L), "a further advance keeps resetting the timer");
    assertFalse(
        d.stalled(103L, 10_500_000_000L), "half a deadline after the last advance is still fresh");
  }

  // ---- negative: a frozen tip past the deadline IS judged stalled -----------------------------

  @Test
  void aFrozenTipPastTheDeadlineStalls() {
    CarryStallDetector d = new CarryStallDetector(DEADLINE_NANOS, 0L);
    assertFalse(d.stalled(100L, 0L)); // baseline at tip 100
    assertFalse(d.stalled(100L, 500_000_000L), "within the deadline the frozen tip is tolerated");
    assertTrue(
        d.stalled(100L, 1_000_000_001L), "a tip frozen for longer than the deadline is a stall");
  }

  @Test
  void aTipThatNeverAdvancesFromOriginStalls() {
    // The window sits at ORIGIN (blockNo 0) — auth succeeded but the producer serves no chain.
    CarryStallDetector d = new CarryStallDetector(DEADLINE_NANOS, 0L);
    assertFalse(d.stalled(0L, 0L)); // baseline at origin
    assertTrue(d.stalled(0L, 2_000_000_000L), "a follow that never delivers a block is a stall");
  }

  @Test
  void anAdvanceAfterANearStallClearsIt() {
    CarryStallDetector d = new CarryStallDetector(DEADLINE_NANOS, 0L);
    assertFalse(d.stalled(100L, 0L));
    assertFalse(d.stalled(100L, 900_000_000L)); // nearly stalled
    assertFalse(d.stalled(101L, 950_000_000L), "a late advance clears the near-stall");
    assertFalse(
        d.stalled(101L, 1_800_000_000L),
        "the deadline is measured from the LAST advance, not the start");
    assertTrue(
        d.stalled(101L, 1_950_000_001L), "and it stalls again a deadline after that advance");
  }

  // ---- validation -----------------------------------------------------------------------------

  @Test
  void aNonPositiveDeadlineIsRejected() {
    assertThrows(IllegalArgumentException.class, () -> new CarryStallDetector(0L, 0L));
    assertThrows(IllegalArgumentException.class, () -> new CarryStallDetector(-1L, 0L));
  }
}
