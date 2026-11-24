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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * The overdue hedge: a head unit whose fetch attempt has run k x the recent median latency (at
 * least the floor) gets another copy, each further copy one more period later, at most maxCopies.
 */
final class OverdueHedgeTest {

  private static final long S = 1_000_000_000L;

  @Test
  void dueAfterKTimesTheMedianAndNotBefore() {
    assertFalse(OverdueHedge.overdue(29 * S, 10 * S, 0, 3, 10 * S, 3));
    assertTrue(OverdueHedge.overdue(30 * S, 10 * S, 0, 3, 10 * S, 3));
  }

  @Test
  void theFloorAppliesWhenTheMedianIsShort() {
    assertFalse(OverdueHedge.overdue(9 * S, S, 0, 3, 10 * S, 3), "3 s is below the 10 s floor");
    assertTrue(OverdueHedge.overdue(10 * S, S, 0, 3, 10 * S, 3));
  }

  @Test
  void eachFurtherCopyWaitsAnotherPeriodUpToTheCap() {
    assertFalse(OverdueHedge.overdue(59 * S, 10 * S, 1, 3, 10 * S, 3));
    assertTrue(OverdueHedge.overdue(60 * S, 10 * S, 1, 3, 10 * S, 3));
    assertTrue(OverdueHedge.overdue(90 * S, 10 * S, 2, 3, 10 * S, 3));
    assertFalse(OverdueHedge.overdue(1_000 * S, 10 * S, 3, 3, 10 * S, 3), "at most 3 copies");
  }

  @Test
  void noMedianYetMeansNoHedge() {
    assertFalse(OverdueHedge.overdue(1_000 * S, 0, 0, 3, 10 * S, 3));
  }

  @Test
  void theAbScheduleAlternatesStartingOff() {
    assertTrue(OverdueHedge.armOn(5 * S, 0, 0), "no schedule: always on");
    assertFalse(OverdueHedge.armOn(5 * S, 0, 900 * S));
    assertTrue(OverdueHedge.armOn(905 * S, 0, 900 * S));
    assertFalse(OverdueHedge.armOn(1_805 * S, 0, 900 * S));
  }

  @Test
  void defaultIsNoHedge() {
    assertFalse(OverdueHedge.configuredOn(null, 0), "default: no hedge");
    assertFalse(OverdueHedge.configuredOn("false", 0));
    assertFalse(OverdueHedge.configuredOn("garbage", 0));
  }

  @Test
  void explicitEnableAndTheAbSwitchStillHedge() {
    assertTrue(OverdueHedge.configuredOn("true", 0), "explicit enable");
    // The A/B period alone selects the schedule, regardless of the default or .overdue.
    assertTrue(OverdueHedge.configuredOn(null, 900));
    assertTrue(OverdueHedge.configuredOn("false", 900));
    // Under the A/B schedule both arms occur: off in the first period, on in the second.
    OverdueHedge ab = new OverdueHedge(OverdueHedge.configuredOn(null, 900), 3, 10_000, 3, 900);
    assertFalse(ab.active(ab.originNanosForTest() + 5 * S), "arm A: off");
    assertTrue(ab.active(ab.originNanosForTest() + 905 * S), "arm B: on");
    assertFalse(ab.active(ab.originNanosForTest() + 1_805 * S), "arm A again");
    // Default-off hedge never fires, in any period.
    OverdueHedge off = new OverdueHedge(OverdueHedge.configuredOn(null, 0), 3, 10_000, 3, 0);
    assertFalse(off.active(off.originNanosForTest() + 905 * S));
  }

  @Test
  void copiesOnlyARunningOverdueAttempt() {
    OverdueHedge h = new OverdueHedge(true, 3, 10_000, 3, 0);
    for (int i = 0; i < 10; i++) {
      h.recordOk(10 * S);
    }
    assertEquals(10 * S, h.median());
    long t0 = 1_000 * S;
    assertFalse(h.shouldCopy(42, 0, t0 + 100 * S), "no attempt running: it waits in the queue");
    h.attemptStarted(42, t0);
    assertFalse(h.shouldCopy(42, 0, t0 + 29 * S));
    assertTrue(h.shouldCopy(42, 0, t0 + 30 * S));
    h.attemptEnded(42, t0);
    assertFalse(h.shouldCopy(42, 0, t0 + 300 * S));
    OverdueHedge off = new OverdueHedge(false, 3, 10_000, 3, 0);
    off.recordOk(10 * S);
    off.attemptStarted(42, t0);
    assertFalse(off.shouldCopy(42, 0, t0 + 300 * S), "switched off");
  }
}
