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

import com.zw3rk.bean.network.protocols.Point;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link SwarmTipGossip} — the SW-1b leading-tip aggregator (the fleet-max reference
 * the frozen-stale bug lacked). Positive: the highest still-fresh sibling wins; a sibling's later
 * (lower) reading replaces its earlier one; the fleet-max block number tracks the leader.
 * Negative/edge: an origin / negative-block observation is never a leader; an observation older
 * than the TTL expires (a departed sibling must not pin a ghost leader); an empty gossip has no
 * leader.
 */
final class SwarmTipGossipTest {

  private static final long TTL_NANOS = 1_000_000_000L; // 1s

  private static Point pointAt(long slot) {
    return Point.at(slot, new byte[] {(byte) slot, 2, 3});
  }

  @Test
  void theHighestFreshSiblingIsTheLeader() {
    SwarmTipGossip g = new SwarmTipGossip(TTL_NANOS);
    long t = 1_000L;
    g.observe("sjc", 4903054, pointAt(100), t);
    g.observe("fra", 4904257, pointAt(200), t); // the leader
    g.observe("iad", 4903054, pointAt(100), t);

    Optional<SwarmTipGossip.Leader> leader = g.leadingTip(t);
    assertTrue(leader.isPresent());
    assertEquals("fra", leader.get().host(), "the highest-tip sibling leads the fleet");
    assertEquals(4904257, leader.get().blockNo());
    assertEquals(200, leader.get().point().slotNo());
    assertEquals(4904257, g.fleetMaxBlockNo(t).getAsLong());
  }

  @Test
  void alaterLowerReadingReplacesAnEarlierMaxForThatHost() {
    SwarmTipGossip g = new SwarmTipGossip(TTL_NANOS);
    g.observe("fra", 4904257, pointAt(200), 1_000L);
    // fra rolled back to a lower tip; its NEW reading must replace the old (no per-host stale max).
    g.observe("fra", 4904200, pointAt(150), 2_000L);
    g.observe("sjc", 4904210, pointAt(160), 2_000L);

    Optional<SwarmTipGossip.Leader> leader = g.leadingTip(2_000L);
    assertEquals("sjc", leader.get().host(), "sjc now leads; fra's stale-high reading is gone");
    assertEquals(4904210, leader.get().blockNo());
  }

  @Test
  void anExpiredObservationIsNotAllowedToPinAGhostLeader() {
    SwarmTipGossip g = new SwarmTipGossip(TTL_NANOS);
    g.observe("departed", 5_000_000, pointAt(300), 0L); // a high tip, then this sibling leaves
    g.observe("live", 4_900_000, pointAt(200), 0L);

    // Well past the TTL: the departed sibling's max must expire so a LIVE sibling leads instead.
    long now = TTL_NANOS + 10L;
    g.observe("live", 4_900_001, pointAt(201), now); // the live one keeps reporting
    Optional<SwarmTipGossip.Leader> leader = g.leadingTip(now);
    assertTrue(leader.isPresent());
    assertEquals("live", leader.get().host(), "the departed sibling's stale max is expired");
    assertEquals(4_900_001, leader.get().blockNo());
  }

  @Test
  void anOriginOrNegativeBlockIsNeverALeader() {
    SwarmTipGossip g = new SwarmTipGossip(TTL_NANOS);
    g.observe("empty", 0, Point.ORIGIN, 1_000L); // an empty / not-yet-synced sibling
    g.observe("negative", -1, pointAt(1), 1_000L); // guarded input
    assertTrue(
        g.leadingTip(1_000L).isEmpty(), "an origin/empty sibling is never offered as leader");
    assertTrue(g.fleetMaxBlockNo(1_000L).isEmpty());
    assertEquals(0, g.size(), "guarded observations are not recorded");
  }

  @Test
  void anEmptyGossipHasNoLeaderAndNoFleetMax() {
    SwarmTipGossip g = new SwarmTipGossip(TTL_NANOS);
    assertTrue(g.leadingTip(0L).isEmpty());
    assertTrue(g.fleetMaxBlockNo(0L).isEmpty());
  }

  @Test
  void forgetDropsADepartedSiblingImmediately() {
    SwarmTipGossip g = new SwarmTipGossip(TTL_NANOS);
    g.observe("fra", 4904257, pointAt(200), 1_000L);
    g.observe("sjc", 4903000, pointAt(100), 1_000L);
    g.forget("fra");
    Optional<SwarmTipGossip.Leader> leader = g.leadingTip(1_000L);
    assertTrue(leader.isPresent());
    assertEquals("sjc", leader.get().host(), "a forgotten sibling no longer leads");
    assertFalse(g.leadingTip(1_000L).get().host().equals("fra"));
  }
}
