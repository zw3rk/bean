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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * Regression (review RELAY-6 — the SW-1L 90 s follow-stall deadline is below the leios inter-block
 * gap, so on magic-164 every quiet-but-keepalive-alive swarm follow was torn down and re-dialed
 * every ~90 s <em>by design</em>, discarding each connection's gossip freshness for nothing).
 *
 * <p>The fix scales the deadline per network via {@link RelayFollowDeadlines}: fast Praos chains
 * keep the tight 90 s base; leios (~100–600 s gaps) is lifted generously above its ~600 s worst
 * gap. These cases drive the real {@link SwarmFollowStallGuard#tickOnce} judgement with a scripted
 * clock (no threads/sockets), asserting a leios-cadence quiet-but-alive follow is NOT torn down at
 * 90 s while a genuine stall past the (scaled) deadline still is, and that preview is unchanged.
 */
final class Regression_relay6_leios_follow_deadline_scales {

  private static final long BASE_MILLIS = RelaySwarm.FOLLOW_STALL_DEADLINE_MILLIS; // 90 s base
  private static final long MILLIS_TO_NANOS = 1_000_000L;
  private static final long POLL_MILLIS = 15_000L;

  private static final long LEIOS_MAGIC = RelayFollowDeadlines.LEIOS_NETWORK_MAGIC; // 164
  private static final long PREVIEW_MAGIC = 2L;
  private static final long PREPROD_MAGIC = 1L;
  private static final long MAINNET_MAGIC = 764824073L;

  private static SwarmFollowStallGuard guard(
      long deadlineNanos, AtomicLong observedTip, AtomicInteger teardowns) {
    return new SwarmFollowStallGuard(
        observedTip::get,
        deadlineNanos,
        POLL_MILLIS,
        teardowns::incrementAndGet,
        () -> true,
        () -> 0L /* clock unused: tickOnce takes an explicit nowNanos */);
  }

  @Test
  void theDeadlineScalesUpForLeiosButLeavesFastChainsAtTheBase() {
    // Fast Praos nets keep the tight base (90 s is already many block-intervals above their gap).
    assertEquals(
        BASE_MILLIS, RelayFollowDeadlines.followStallDeadlineMillis(PREVIEW_MAGIC, BASE_MILLIS));
    assertEquals(
        BASE_MILLIS, RelayFollowDeadlines.followStallDeadlineMillis(PREPROD_MAGIC, BASE_MILLIS));
    assertEquals(
        BASE_MILLIS, RelayFollowDeadlines.followStallDeadlineMillis(MAINNET_MAGIC, BASE_MILLIS));

    // Leios is lifted generously above its ~600 s worst inter-block gap.
    long leios = RelayFollowDeadlines.followStallDeadlineMillis(LEIOS_MAGIC, BASE_MILLIS);
    assertTrue(
        leios >= RelayFollowDeadlines.LEIOS_MIN_FOLLOW_STALL_DEADLINE_MILLIS,
        "leios follow-stall deadline is lifted to at least the leios minimum (got "
            + leios
            + " ms)");
    assertTrue(
        leios > 600_000L,
        "leios follow-stall deadline must be generously above the ~600 s worst gap (got "
            + leios
            + " ms)");
  }

  @Test
  void aLeiosCadenceQuietButAliveFollowIsNotTornDownAt90sButAGenuineStallStillReaps() {
    long leiosDeadlineNanos =
        RelayFollowDeadlines.followStallDeadlineMillis(LEIOS_MAGIC, BASE_MILLIS) * MILLIS_TO_NANOS;
    AtomicLong observed = new AtomicLong(500_000); // some leios tip block number
    AtomicInteger teardowns = new AtomicInteger();
    SwarmFollowStallGuard g = guard(leiosDeadlineNanos, observed, teardowns);

    assertFalse(g.tickOnce(0L), "first sample seeds the baseline — never an immediate teardown");

    // The RELAY-6 crux: 90 s of a quiet-but-keepalive-alive leios follow must NOT be a teardown
    // (the old fixed 90 s deadline reaped here, churning the follow every block gap).
    assertFalse(
        g.tickOnce(90_000L * MILLIS_TO_NANOS),
        "a leios follow quiet for 90 s is normal, not a stall — must NOT be torn down");
    // Still within a routine leios gap (~100–600 s): still no teardown.
    assertFalse(
        g.tickOnce(500_000L * MILLIS_TO_NANOS),
        "a leios follow quiet for 500 s (a routine inter-block gap) is not a stall");

    // A block finally arrives (a roll-forward observed) — the freeze timer resets.
    observed.set(500_001);
    assertFalse(
        g.tickOnce(510_000L * MILLIS_TO_NANOS),
        "an advancing observed tip resets the freeze timer");

    // Now a GENUINE stall: frozen past the (scaled) leios deadline from the last advance ⇒ reap.
    assertTrue(
        g.tickOnce(510_000L * MILLIS_TO_NANOS + leiosDeadlineNanos + 1L),
        "a leios follow frozen past the scaled deadline is a real stall ⇒ tear down + reconnect");
    assertEquals(1, teardowns.get(), "exactly one teardown, only for the genuine stall");
  }

  @Test
  void previewKeepsTheTight90sDeadlineSoAKeepaliveMaskedStallStillReapsPromptly() {
    long previewDeadlineNanos =
        RelayFollowDeadlines.followStallDeadlineMillis(PREVIEW_MAGIC, BASE_MILLIS)
            * MILLIS_TO_NANOS;
    AtomicLong observed = new AtomicLong(9_000);
    AtomicInteger teardowns = new AtomicInteger();
    SwarmFollowStallGuard g = guard(previewDeadlineNanos, observed, teardowns);

    assertFalse(g.tickOnce(0L), "baseline");
    // On the fast preview chain the SAME 90-s-frozen follow IS a stall — the tight base is retained
    // so a keepalive-masked ChainSync freeze reconnects before the fleet-max gossip lapses.
    assertTrue(
        g.tickOnce(90_000L * MILLIS_TO_NANOS + 1L),
        "preview keeps the tight 90 s deadline — a follow frozen past it is torn down");
    assertEquals(1, teardowns.get());
  }
}
