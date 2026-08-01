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

/**
 * A5 (#101): escalating reconnect backoff for a persistently-failing upstream. A per-block poison —
 * the leios Dijkstra-CDDL-shift class, where every block decode throws — is already CONTAINED to
 * its own net's follow loop (a decode throw → reconnect), but at a FIXED backoff it churns
 * connect→throw→backoff forever, burning shared CPU + log volume on the 1-vCPU box that also
 * carries the healthy nets. This bounds that cost: the base backoff holds for the first {@link
 * #ESCALATE_AFTER_CONSECUTIVE_FAILURES} consecutive failures (so a normal transient reconnect is
 * unchanged), then doubles per further consecutive failure up to {@link #MAX_BACKOFF_MILLIS}. Any
 * clean session resets the count (the caller passes 0), so a recovered upstream is followed at the
 * base cadence again.
 *
 * <p>A pure function so the policy is unit-testable in isolation (rule 0); the loops that own the
 * consecutive-failure counter live in {@link RelayFollower} and {@link RelaySwarm}.
 */
public final class RelayBackoff {

  /** The base backoff holds for this many consecutive failures before escalation begins. */
  public static final int ESCALATE_AFTER_CONSECUTIVE_FAILURES = 5;

  /** The escalated backoff never exceeds this ceiling. */
  public static final long MAX_BACKOFF_MILLIS = 60_000L;

  private RelayBackoff() {}

  /**
   * The backoff (ms) for {@code consecutiveFailures} consecutive follow failures given {@code
   * baseMillis}: the base for the first {@link #ESCALATE_AFTER_CONSECUTIVE_FAILURES} failures, then
   * doubled per further failure, capped at {@link #MAX_BACKOFF_MILLIS}. A clean session resets the
   * caller's count to 0 ⇒ the base cadence.
   */
  public static long backoffMillis(long baseMillis, int consecutiveFailures) {
    long base = Math.max(0L, baseMillis);
    if (consecutiveFailures <= ESCALATE_AFTER_CONSECUTIVE_FAILURES) {
      return Math.min(base, MAX_BACKOFF_MILLIS);
    }
    // Double per failure past the threshold. The `< MAX` loop guard stops well before any long
    // overflow (base ≥ 1 reaches the 60 s cap in ≤ ~26 doublings), so this is overflow-safe for any
    // consecutiveFailures.
    int doublings = consecutiveFailures - ESCALATE_AFTER_CONSECUTIVE_FAILURES;
    long escalated = base;
    for (int i = 0; i < doublings && escalated < MAX_BACKOFF_MILLIS; i++) {
      escalated *= 2;
    }
    return Math.min(escalated, MAX_BACKOFF_MILLIS);
  }
}
