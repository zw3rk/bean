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
 * Unit tests for {@link SwarmFollowStallGuard#tickOnce} — the pure SW-1L chain-progress judgement
 * for one swarm peer-follow, driven with a scripted clock so no threads/sockets are needed.
 *
 * <p>The guard exists because a keepalive-<em>ALIVE</em> / ChainSync-<em>FROZEN</em> stall (task
 * #175, RCA SW-1L) parks a swarm follow forever: the mux bearer read timeout never fires (keepalive
 * traffic keeps refreshing it), so the follow's served tip freezes AND its tip-observer stops
 * firing — starving the SW-1 fleet-max gossip until it TTL-expires and the {@link
 * SwarmBackhaulWatchdog} goes blind. The guard samples the tip observed FROM this follow and, when
 * it has not advanced past a deadline, tears the follow down so the swarm reconnects (a fresh
 * connection is unaffected by the wedge — it both catches the follower up and re-establishes the
 * gossip observation).
 *
 * <p>Positive: an observed tip frozen past the deadline ⇒ exactly one teardown. Negative/edge, the
 * false-teardown guards: a follow that keeps observing newer tips is never torn down; a quiet gap
 * strictly below the deadline is not a stall; and a never-observed follow (the connect-before-
 * intersect wedge) is torn down after the deadline so it reconnects.
 */
final class SwarmFollowStallGuardTest {

  private static final long DEADLINE_NANOS = 100L;
  private static final long POLL_MILLIS = 1_000L;

  private static SwarmFollowStallGuard guard(AtomicLong observedTip, AtomicInteger teardowns) {
    return new SwarmFollowStallGuard(
        observedTip::get,
        DEADLINE_NANOS,
        POLL_MILLIS,
        teardowns::incrementAndGet,
        () -> true,
        () -> 0L /* clock unused: tickOnce takes an explicit nowNanos below */);
  }

  @Test
  void aFollowWhoseObservedTipStaysFrozenIsTornDown() {
    AtomicLong observed = new AtomicLong(135_405);
    AtomicInteger teardowns = new AtomicInteger();
    SwarmFollowStallGuard g = guard(observed, teardowns);

    assertFalse(g.tickOnce(0L), "first sample seeds the baseline — never an immediate teardown");
    assertTrue(
        g.tickOnce(DEADLINE_NANOS + 1L),
        "the observed tip stayed frozen past the deadline ⇒ tear the wedged follow down");
    assertEquals(1, teardowns.get());
  }

  @Test
  void aFollowThatKeepsObservingNewTipsIsNeverTornDown() {
    AtomicLong observed = new AtomicLong(135_405);
    AtomicInteger teardowns = new AtomicInteger();
    SwarmFollowStallGuard g = guard(observed, teardowns);

    g.tickOnce(0L); // baseline
    observed.set(135_406); // a roll-forward observed — the follow is making ChainSync progress
    assertFalse(g.tickOnce(DEADLINE_NANOS + 1L), "an advancing observed tip resets the freeze timer");
    observed.set(135_407);
    assertFalse(g.tickOnce(2 * DEADLINE_NANOS + 2L), "still advancing ⇒ healthy, not stalled");
    assertEquals(0, teardowns.get());
  }

  @Test
  void aQuietGapStrictlyBelowTheDeadlineIsNotAStall() {
    AtomicLong observed = new AtomicLong(135_405);
    AtomicInteger teardowns = new AtomicInteger();
    SwarmFollowStallGuard g = guard(observed, teardowns);

    g.tickOnce(0L); // baseline
    assertFalse(g.tickOnce(DEADLINE_NANOS), "exactly at the deadline is not yet past it");
    assertEquals(0, teardowns.get());
  }

  @Test
  void aFollowThatNeverObservesAnyTipIsTornDownAfterTheDeadline() {
    // The connect-before-intersect wedge: the follow handshakes but the peer never answers
    // findIntersect, so no tip is ever observed (the sentinel stays). It must still reconnect.
    AtomicLong observed = new AtomicLong(Long.MIN_VALUE);
    AtomicInteger teardowns = new AtomicInteger();
    SwarmFollowStallGuard g = guard(observed, teardowns);

    assertFalse(g.tickOnce(0L), "baseline");
    assertTrue(
        g.tickOnce(DEADLINE_NANOS + 1L),
        "a follow that never observed a tip is wedged pre-intersect ⇒ tear down + reconnect");
    assertEquals(1, teardowns.get());
  }
}
