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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The vote pulse must land JUST AFTER a slot boundary, not at an arbitrary phase.
 *
 * <p>A Leios certificate freezes the instant a node's verified weight first crosses tau, so
 * inclusion is a sub-second arrival race. The vote window opens on a slot boundary
 * ({@code announce+3}), but the pulse slept a flat 250 ms, giving a uniform 0-250 ms delay before
 * the gate was even evaluated — a mean of ~125 ms handed away on every vote. Measured cast offsets
 * confirmed it: p50 149 ms, i.e. essentially all pulse quantization rather than network or closure
 * cost.
 *
 * <p>Aligning costs nothing: the sleep is still capped at the old cadence, so responsiveness away
 * from a boundary is unchanged; only the final hop before a boundary is shortened to land on it.
 */
final class LeiosVotePulseAlignmentTest {

  @Test
  @Timeout(30)
  void farFromABoundaryTheOldCadenceIsKept() {
    // 900ms away: sleeping the full cadence is correct, we would only wake early for nothing.
    assertEquals(
        LeiosProducerService.VOTE_PULSE_MILLIS,
        LeiosProducerService.pulseSleepMillis(900),
        "away from a boundary the pulse keeps its old 250ms cadence");
  }

  @Test
  @Timeout(30)
  void justBeforeABoundaryTheSleepLandsOnIt() {
    long sleep = LeiosProducerService.pulseSleepMillis(120);
    assertTrue(sleep >= 120, "must not wake BEFORE the boundary — voting early is not permitted");
    assertTrue(sleep <= 120 + 20, "and must not overshoot it by more than a hair, got " + sleep);
  }

  @Test
  @Timeout(30)
  void aBoundaryExactlyAtTheCadenceEdgeStillLandsAfterIt() {
    long sleep = LeiosProducerService.pulseSleepMillis(LeiosProducerService.VOTE_PULSE_MILLIS);
    assertTrue(
        sleep >= LeiosProducerService.VOTE_PULSE_MILLIS,
        "never wake before the boundary, got " + sleep);
  }

  @Test
  @Timeout(30)
  void neverBusyLoopsWhenTheBoundaryIsNowOrPast() {
    for (long m : new long[] {0, -1, -5000}) {
      long sleep = LeiosProducerService.pulseSleepMillis(m);
      assertTrue(sleep > 0, "a non-positive boundary must still sleep, got " + sleep + " for " + m);
      assertTrue(sleep <= LeiosProducerService.VOTE_PULSE_MILLIS, "and never longer than a cadence");
    }
  }

  @Test
  @Timeout(30)
  void castDecompositionSeparatesFetchWaitFromQuantization() {
    // Learned at 1000, closure at 1400, cast at 1500: 400ms of fetch, 500ms total.
    String slowFetch = LeiosProducerService.castDecomposition(1000, 1400, 1500);
    assertTrue(slowFetch.contains("seen2closure=400"), slowFetch);
    assertTrue(slowFetch.contains("seen2cast=500"), slowFetch);
    // Closure was instant but the cast still took 240ms => pulse quantization, not fetch.
    String quantized = LeiosProducerService.castDecomposition(1000, 1000, 1240);
    assertTrue(quantized.contains("seen2closure=0"), quantized);
    assertTrue(quantized.contains("seen2cast=240"), quantized);
  }

  @Test
  @Timeout(30)
  void castDecompositionSaysUnknownRatherThanInventingAZero() {
    // A missing stamp must never render as 0 -- that would read as "instant" and silently
    // exonerate the very stage we are trying to measure.
    assertTrue(LeiosProducerService.castDecomposition(0, 1400, 1500).contains("seen2closure=?"));
    assertTrue(LeiosProducerService.castDecomposition(0, 1400, 1500).contains("seen2cast=?"));
    assertTrue(LeiosProducerService.castDecomposition(1000, 0, 1500).contains("seen2closure=?"));
    assertTrue(
        LeiosProducerService.castDecomposition(1000, 0, 1500).contains("seen2cast=500"),
        "a missing closure stamp must not suppress the total, which is still known");
  }

  @Test
  @Timeout(30)
  void theSleepIsNeverLongerThanTheOldCadence() {
    for (long m = -10; m <= 3000; m += 7) {
      long sleep = LeiosProducerService.pulseSleepMillis(m);
      assertTrue(
          sleep > 0 && sleep <= LeiosProducerService.VOTE_PULSE_MILLIS,
          "boundary=" + m + " gave sleep=" + sleep + " — alignment must never slow the pulse");
    }
  }
}
