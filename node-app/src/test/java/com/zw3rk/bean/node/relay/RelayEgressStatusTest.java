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

import org.junit.jupiter.api.Test;

/** P3.2 (6.3): the producer-side relay-egress health line + alarm ({@link RelayEgressStatus}). */
final class RelayEgressStatusTest {

  private static final long S = 1_000_000_000L; // one second in nanos
  private static final long ALARM_MS = 60_000L; // alarm after 60s down

  @Test
  void freshStatusIsDownWithBootReasonAndNotAlarmed() {
    RelayEgressStatus s = new RelayEgressStatus("relay.example", 4001, 0);
    assertFalse(s.connected());
    assertFalse(s.alarmed(ALARM_MS, 0), "0s down is under the alarm threshold");
    String line = s.heartbeatLine(0, ALARM_MS);
    assertTrue(line.contains("relay-egress relay.example:4001 DOWN"), line);
    assertTrue(line.contains("reason=not yet connected"), line);
    assertTrue(line.contains("(down 0s)"), line);
    assertFalse(line.contains("ALARM"), "no alarm before the threshold");
  }

  @Test
  void upServedShowsBlockNoAndAgeGrowsUntilTheTipAdvances() {
    RelayEgressStatus s = new RelayEgressStatus("r", 4002, 0);
    s.markUp(0);
    s.markServed(500, 0);
    assertTrue(s.connected());
    assertEquals(500, s.lastServedBlockNo());
    // 2s later the served tip has not advanced ⇒ age = 2s.
    assertTrue(s.heartbeatLine(2 * S, ALARM_MS).contains("UP served=500 age=2s"), "stale tip age");
    // The tip advances ⇒ age resets.
    s.markServed(501, 3 * S);
    assertTrue(s.heartbeatLine(3 * S, ALARM_MS).contains("UP served=501 age=0s"), "advanced tip");
    // A lower/equal block number never rewinds the served tip.
    s.markServed(400, 4 * S);
    assertEquals(501, s.lastServedBlockNo(), "served tip does not go backwards");
  }

  @Test
  void sustainedDownRaisesNamedAlarmPastThreshold() {
    RelayEgressStatus s = new RelayEgressStatus("r", 4001, 0);
    s.markUp(0);
    s.markServed(10, 0);
    s.markDown("connection dropped", 1 * S); // down since t=1s
    // Just dropped: DOWN, not yet alarmed.
    assertFalse(s.alarmed(ALARM_MS, 1 * S));
    String early = s.heartbeatLine(1 * S, ALARM_MS);
    assertTrue(early.contains("DOWN reason=connection dropped (down 0s)"), early);
    assertFalse(early.contains("ALARM"), early);
    // 70s of continuous downtime crosses the 60s threshold ⇒ named ALARM.
    long later = 1 * S + 70 * S;
    assertTrue(s.alarmed(ALARM_MS, later));
    String alarmed = s.heartbeatLine(later, ALARM_MS);
    assertTrue(alarmed.contains("(down 70s)"), alarmed);
    assertTrue(alarmed.contains("⚠ ALARM"), alarmed);
  }

  @Test
  void repeatedMarkDownKeepsTheOriginalDownSinceButRefreshesReason() {
    // Regression: the serve loop calls markDown on the catch path AND after the park loop exits.
    // A second markDown while already down must NOT reset the down-since instant (the reported
    // downtime must be cumulative + honest), only update the reason.
    RelayEgressStatus s = new RelayEgressStatus("r", 4001, 0);
    s.markUp(0);
    s.markServed(1, 0);
    s.markDown("dropped", 1 * S); // first transition into DOWN at t=1s
    s.markDown("egress session ended", 5 * S); // already down: keeps down-since=1s
    long now = 1 * S + 65 * S; // 65s after the ORIGINAL down instant
    assertTrue(s.alarmed(ALARM_MS, now), "downtime measured from the first drop, not the latest");
    String line = s.heartbeatLine(now, ALARM_MS);
    assertTrue(line.contains("reason=egress session ended"), line);
    assertTrue(line.contains("(down 65s)"), line);
  }

  @Test
  void reconnectClearsTheDownStateAndReason() {
    RelayEgressStatus s = new RelayEgressStatus("r", 4001, 0);
    s.markDown("connect failed", 1 * S);
    assertFalse(s.connected());
    s.markUp(2 * S); // the relay comes back
    assertTrue(s.connected());
    s.markServed(42, 2 * S);
    String line = s.heartbeatLine(2 * S, ALARM_MS);
    assertTrue(line.contains("UP served=42"), line);
    assertFalse(line.contains("DOWN"), line);
  }
}
