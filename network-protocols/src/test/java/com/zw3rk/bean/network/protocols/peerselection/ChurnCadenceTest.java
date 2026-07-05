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
package com.zw3rk.bean.network.protocols.peerselection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** {@link ChurnCadence}: the slow, jittered, at-most-once-per-interval churn gate. */
final class ChurnCadenceTest {

  /** No jitter ⇒ a clean interval so the boundary is exact. */
  private static ChurnCadence fixed(long intervalMillis, AtomicLong clock) {
    return new ChurnCadence(intervalMillis, 0L, clock::get, new Random(1));
  }

  // ---- positive: the gate fires on the interval edge, at most once per interval ----------------

  @Test
  void doesNotFireBeforeTheFirstInterval() {
    AtomicLong clock = new AtomicLong(0);
    ChurnCadence c = fixed(1000, clock);
    assertFalse(c.churnDue(), "no churn at t=0");
    clock.set(999);
    assertFalse(c.churnDue(), "no churn just before the interval");
  }

  @Test
  void firesOnceOnTheIntervalEdgeThenReArms() {
    AtomicLong clock = new AtomicLong(0);
    ChurnCadence c = fixed(1000, clock);
    clock.set(1000);
    assertTrue(c.churnDue(), "churn is due one interval out");
    assertFalse(c.churnDue(), "and only ONCE — polling again at the same instant does not re-fire");
    clock.set(1999);
    assertFalse(c.churnDue(), "still holds false through the next interval");
    clock.set(2000);
    assertTrue(c.churnDue(), "fires again one interval after the last churn");
  }

  @Test
  void frequentPollingStillChurnsAtMostOncePerInterval() {
    // The reconcile loop polls every reconcile AND after every fast eviction (seconds apart); the
    // gate must still gate to one churn per interval regardless of how often it is asked.
    AtomicLong clock = new AtomicLong(0);
    ChurnCadence c = fixed(1000, clock);
    int fires = 0;
    for (long t = 0; t <= 10_000; t += 50) { // 200 polls across ~10 intervals
      clock.set(t);
      if (c.churnDue()) {
        fires++;
      }
    }
    assertEquals(10, fires, "exactly one churn per 1000ms interval across 10 intervals, not 200");
  }

  // ---- the reference cadence + jitter bounds ---------------------------------------------------

  @Test
  void deadlineCadenceIsThe3300sReferenceInterval() {
    AtomicLong clock = new AtomicLong(0);
    ChurnCadence c = ChurnCadence.deadline(clock::get, new Random(42));
    assertEquals(3_300_000L, c.baseIntervalMillis(), "reference deadline base = 3300 s");
    assertEquals(600_000L, c.maxFuzzMillis(), "reference deadline jitter = U[0,600 s]");
  }

  @Test
  void forIntervalDerivesTheReferenceJitterRatioExactlyAt3300s() {
    AtomicLong clock = new AtomicLong(0);
    ChurnCadence c = ChurnCadence.forInterval(3_300_000L, clock::get, new Random(7));
    assertEquals(3_300_000L, c.baseIntervalMillis());
    assertEquals(600_000L, c.maxFuzzMillis(), "3300 s * 6/33 = exactly the reference 600 s jitter");
  }

  @Test
  void jitterKeepsEachIntervalWithinBaseAndBasePlusMaxFuzz() {
    AtomicLong clock = new AtomicLong(0);
    long base = 3_300_000L;
    long maxFuzz = 600_000L;
    ChurnCadence c = new ChurnCadence(base, maxFuzz, clock::get, new Random(12345));
    long last = 0;
    for (int i = 0; i < 200; i++) {
      long next = c.nextChurnAtMillis();
      long gap = next - last;
      assertTrue(
          gap >= base && gap <= base + maxFuzz,
          "each jittered interval lies in [base, base+maxFuzz]; was " + gap);
      last = next;
      clock.set(next); // land exactly on the edge to re-arm
      assertTrue(c.churnDue());
    }
  }

  // ---- negative / edges ------------------------------------------------------------------------

  @Test
  void rejectsANonPositiveInterval() {
    AtomicLong clock = new AtomicLong(0);
    assertThrows(
        IllegalArgumentException.class, () -> new ChurnCadence(0, 100, clock::get, new Random()));
    assertThrows(
        IllegalArgumentException.class, () -> new ChurnCadence(-1, 100, clock::get, new Random()));
  }

  @Test
  void zeroJitterGivesADeterministicFixedInterval() {
    AtomicLong clock = new AtomicLong(0);
    ChurnCadence c = new ChurnCadence(1000, 0, clock::get, new Random());
    assertEquals(1000, c.nextChurnAtMillis(), "no jitter ⇒ exactly the base interval");
  }
}
