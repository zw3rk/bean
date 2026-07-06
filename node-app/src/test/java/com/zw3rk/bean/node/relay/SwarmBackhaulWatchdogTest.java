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

import com.zw3rk.bean.network.protocols.Point;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link SwarmBackhaulWatchdog#stalledLeader} — the pure SW-1a maybe-stale judgement
 * (wall-clock freeze AND absolute-lag below the gossiped fleet-max), driven with a scripted clock
 * so no threads/sockets are needed.
 *
 * <p>Positive: a served tip frozen past the deadline while a sibling leads by more than the margin
 * ⇒ the leader is returned (drive a directed re-anchor). Negative/edge, the false-teardown guards:
 * an advancing tip resets the freeze timer (never stale); a machine <em>at</em> the fleet-leading
 * tip is never stale even when quiet (the false-positive PARKED fix); a lead within the margin is
 * ignored; and no fresh gossip ⇒ no blind re-anchor.
 */
final class SwarmBackhaulWatchdogTest {

  private static final long DEADLINE_NANOS = 100L;
  private static final long TTL_NANOS = 10_000L;
  private static final long MARGIN = 3;

  private static Point pointAt(long slot) {
    return Point.at(slot, new byte[] {(byte) slot, 7});
  }

  /** A watchdog over a mutable local-tip holder + a gossip, recording each directed re-anchor. */
  private static SwarmBackhaulWatchdog watchdog(
      AtomicLong localTip, SwarmTipGossip gossip, List<SwarmTipGossip.Leader> reanchors) {
    return new SwarmBackhaulWatchdog(
        localTip::get,
        gossip,
        MARGIN,
        DEADLINE_NANOS,
        1_000L,
        reanchors::add,
        () -> true,
        () -> 0L /* clock unused: stalledLeader/ tickOnce take an explicit nowNanos below */);
  }

  @Test
  void aFrozenTipBehindAnAheadLeaderYieldsTheLeader() {
    AtomicLong localTip = new AtomicLong(4903054);
    SwarmTipGossip gossip = new SwarmTipGossip(TTL_NANOS);
    gossip.observe("fra", 4904257, pointAt(200), 0L); // the leader, far ahead
    SwarmBackhaulWatchdog wd = watchdog(localTip, gossip, new ArrayList<>());

    wd.stalledLeader(0L); // seed the freeze baseline (never an immediate reap)
    // The tip stays frozen; well past the deadline it is maybe-stale and the leader is offered.
    Optional<SwarmTipGossip.Leader> leader = wd.stalledLeader(DEADLINE_NANOS + 1L);
    assertTrue(leader.isPresent(), "frozen + behind fleet-max ⇒ directed re-anchor");
    assertEquals("fra", leader.get().host());
    assertEquals(4904257, leader.get().blockNo());
  }

  @Test
  void anAdvancingTipIsNeverStale() {
    AtomicLong localTip = new AtomicLong(4903054);
    SwarmTipGossip gossip = new SwarmTipGossip(TTL_NANOS);
    gossip.observe("fra", 4904257, pointAt(200), 0L);
    SwarmBackhaulWatchdog wd = watchdog(localTip, gossip, new ArrayList<>());

    wd.stalledLeader(0L); // baseline at 4903054
    localTip.set(4903100); // the follow advanced — resets the freeze timer
    assertTrue(
        wd.stalledLeader(DEADLINE_NANOS + 1L).isEmpty(), "an advancing tip is healthy, not stale");
  }

  @Test
  void aMachineAtTheFleetLeadingTipIsNeverStaleEvenWhenQuiet() {
    // The classic false-positive: fra IS the leading tip yet sat quiet across a slow-block gap.
    AtomicLong localTip = new AtomicLong(4904257);
    SwarmTipGossip gossip = new SwarmTipGossip(TTL_NANOS);
    gossip.observe("self-mirror", 4904257, pointAt(200), 0L); // fleet-max == our own tip
    SwarmBackhaulWatchdog wd = watchdog(localTip, gossip, new ArrayList<>());

    wd.stalledLeader(0L); // baseline
    // Frozen for a long time, but we ARE the leading tip ⇒ NOT stale (no false teardown).
    assertTrue(
        wd.stalledLeader(DEADLINE_NANOS + 1L).isEmpty(),
        "a machine at the fleet-leading tip is quiet, not stalled");
  }

  @Test
  void aLeadWithinTheMarginDoesNotTripAReanchor() {
    AtomicLong localTip = new AtomicLong(4904257);
    SwarmTipGossip gossip = new SwarmTipGossip(TTL_NANOS);
    gossip.observe("fra", 4904257 + MARGIN, pointAt(200), 0L); // ahead, but only by the margin
    SwarmBackhaulWatchdog wd = watchdog(localTip, gossip, new ArrayList<>());

    wd.stalledLeader(0L);
    assertTrue(
        wd.stalledLeader(DEADLINE_NANOS + 1L).isEmpty(),
        "a lead within the margin is a live micro-gap, not a stall");
  }

  @Test
  void noFreshGossipMeansNoBlindReanchor() {
    AtomicLong localTip = new AtomicLong(4903054);
    SwarmTipGossip gossip = new SwarmTipGossip(TTL_NANOS); // empty
    SwarmBackhaulWatchdog wd = watchdog(localTip, gossip, new ArrayList<>());

    wd.stalledLeader(0L);
    assertTrue(
        wd.stalledLeader(DEADLINE_NANOS + 1L).isEmpty(),
        "frozen but no known leader ⇒ never re-anchor blindly");
  }
}
