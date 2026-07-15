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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * A5 (#101): the escalating reconnect-backoff policy ({@link RelayBackoff}). The base cadence holds
 * for the first {@link RelayBackoff#ESCALATE_AFTER_CONSECUTIVE_FAILURES} consecutive failures, then
 * doubles per further failure up to {@link RelayBackoff#MAX_BACKOFF_MILLIS} — so a poisoned upstream
 * (the leios per-block decode-throw class) cannot churn connect→throw→backoff at the fixed base rate
 * forever, burning shared CPU/log on the 1-vCPU box.
 */
final class RelayBackoffTest {

  private static final long BASE = 100L;

  @Test
  void theFirstFiveConsecutiveFailuresStayAtBase() {
    for (int cf = 0; cf <= RelayBackoff.ESCALATE_AFTER_CONSECUTIVE_FAILURES; cf++) {
      assertEquals(BASE, RelayBackoff.backoffMillis(BASE, cf), "consecutiveFailures=" + cf);
    }
  }

  @Test
  void itDoublesPerFailurePastTheThreshold() {
    assertEquals(200L, RelayBackoff.backoffMillis(BASE, 6), "×2 at the first failure past the 5");
    assertEquals(400L, RelayBackoff.backoffMillis(BASE, 7), "×4");
    assertEquals(800L, RelayBackoff.backoffMillis(BASE, 8), "×8");
    assertEquals(1_600L, RelayBackoff.backoffMillis(BASE, 9), "×16");
  }

  @Test
  void itCapsAtSixtySeconds() {
    assertEquals(
        RelayBackoff.MAX_BACKOFF_MILLIS,
        RelayBackoff.backoffMillis(BASE, 100),
        "a long churn caps at 60 s");
    // Monotone non-decreasing and never above the cap for any count (also overflow-safe).
    long prev = 0;
    for (int cf = 0; cf < 5_000; cf++) {
      long b = RelayBackoff.backoffMillis(BASE, cf);
      assertTrue(b <= RelayBackoff.MAX_BACKOFF_MILLIS, "never exceeds the cap at cf=" + cf);
      assertTrue(b >= prev, "non-decreasing at cf=" + cf);
      prev = b;
    }
  }

  @Test
  void aBaseAlreadyAboveTheCapIsClampedToTheCap() {
    assertEquals(
        RelayBackoff.MAX_BACKOFF_MILLIS,
        RelayBackoff.backoffMillis(100_000L, 0),
        "a base above 60 s is clamped even before any escalation");
  }
}
