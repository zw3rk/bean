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
package com.zw3rk.bean.sentry.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The pure scaling + hysteresis logic of the memory-pressure connection governor. */
final class MemoryGovernorTest {

  private static final long LIMIT = 207L << 20; // a "256mb" fly microVM exposes ~207 MiB
  private static final int MAX = 10;
  private static final int MIN = 3;

  private static long mib(double m) {
    return (long) (m * (1L << 20));
  }

  @Test
  void fullTargetWhenComfortable() {
    assertEquals(MAX, MemoryGovernor.targetForRss(mib(100), LIMIT, MAX, MIN), "48% → full");
    assertEquals(
        MAX, MemoryGovernor.targetForRss(mib(128), LIMIT, MAX, MIN), "≈62% (shed start) → full");
  }

  @Test
  void floorTargetUnderHighPressure() {
    assertEquals(MIN, MemoryGovernor.targetForRss(mib(145), LIMIT, MAX, MIN), "≈70% (floor) → min");
    assertEquals(MIN, MemoryGovernor.targetForRss(mib(200), LIMIT, MAX, MIN), "97% → min");
  }

  @Test
  void scalesDownAcrossTheBand() {
    int mid = MemoryGovernor.targetForRss(mib(137), LIMIT, MAX, MIN); // ~66%, mid-band
    assertTrue(mid > MIN && mid < MAX, "mid-band target is between floor and ceiling: " + mid);
    // Monotonic non-increasing as RSS rises through the band.
    assertTrue(
        MemoryGovernor.targetForRss(mib(133), LIMIT, MAX, MIN)
            >= MemoryGovernor.targetForRss(mib(140), LIMIT, MAX, MIN),
        "higher RSS ⇒ not a higher target");
  }

  @Test
  void disabledWhenNoLimitOrNoReading() {
    assertEquals(
        MAX, MemoryGovernor.targetForRss(mib(200), 0, MAX, MIN), "no limit ⇒ full (no scaling)");
    assertEquals(MAX, MemoryGovernor.targetForRss(0, LIMIT, MAX, MIN), "no RSS reading ⇒ full");
  }

  @Test
  void hysteresisShedsFastButRestoresOnlyWhenLow() {
    long restore = (long) (LIMIT * MemoryGovernor.RESTORE_FRAC); // ~56%
    // Pressure rising: cut immediately regardless of the restore band.
    assertEquals(4, MemoryGovernor.next(10, 4, mib(140), restore), "ideal<applied ⇒ shed now");
    // Eased but still above the restore band: HOLD (don't flap back up).
    assertEquals(4, MemoryGovernor.next(4, 10, mib(125), restore), "above restore ⇒ hold");
    // Comfortably below the restore band: allow growth back toward the ceiling.
    assertEquals(10, MemoryGovernor.next(4, 10, mib(100), restore), "below restore ⇒ restore");
    // No change requested.
    assertEquals(7, MemoryGovernor.next(7, 7, mib(120), restore));
  }
}
