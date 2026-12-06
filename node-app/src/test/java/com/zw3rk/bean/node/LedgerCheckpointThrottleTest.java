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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** The settled-ledger checkpoint throttle: interval, epoch-boundary override, legacy cadence. */
class LedgerCheckpointThrottleTest {

  private static final long EPOCH_LEN = 1000;
  private static final long SEC = 1_000_000_000L;

  @Test
  void firstCallIsDueThenThrottledWithinTheInterval() {
    AtomicLong now = new AtomicLong();
    var t = new LedgerCheckpointThrottle(1800, s -> s / EPOCH_LEN, now::get);
    assertTrue(t.due(10));
    t.ran(10);
    now.addAndGet(60 * SEC);
    assertFalse(t.due(20), "a 60 s tick inside the 30 min interval must not serialise the ledger");
    now.addAndGet(1740 * SEC);
    assertTrue(t.due(30), "due once the interval has elapsed");
  }

  @Test
  void epochChangeOverridesTheInterval() {
    AtomicLong now = new AtomicLong();
    var t = new LedgerCheckpointThrottle(1800, s -> s / EPOCH_LEN, now::get);
    t.ran(999);
    now.addAndGet(60 * SEC);
    assertFalse(t.due(999));
    assertTrue(t.due(1000), "the settled tip crossed into a new epoch");
  }

  @Test
  void withoutAnEpochScheduleOnlyTheIntervalApplies() {
    AtomicLong now = new AtomicLong();
    var t = new LedgerCheckpointThrottle(1800, null, now::get);
    t.ran(1);
    now.addAndGet(60 * SEC);
    assertFalse(t.due(1_000_000));
  }

  @Test
  void zeroIntervalKeepsTheEveryTickBehaviour() {
    AtomicLong now = new AtomicLong();
    var t = new LedgerCheckpointThrottle(0, s -> s / EPOCH_LEN, now::get);
    t.ran(1);
    assertTrue(t.due(1));
  }

  @Test
  void aFailedRunIsRetriedNextTick() {
    AtomicLong now = new AtomicLong();
    var t = new LedgerCheckpointThrottle(1800, null, now::get);
    // ran() is only called after advanceTo returns; an exception skips it, so still due.
    assertTrue(t.due(5));
    now.addAndGet(60 * SEC);
    assertTrue(t.due(5));
  }

  @Test
  void propertyParsingFallsBackToTheDefault() {
    String old = System.getProperty(LedgerCheckpointThrottle.INTERVAL_PROPERTY);
    try {
      System.setProperty(LedgerCheckpointThrottle.INTERVAL_PROPERTY, "junk");
      org.junit.jupiter.api.Assertions.assertEquals(
          1800, LedgerCheckpointThrottle.configuredIntervalSec());
      System.setProperty(LedgerCheckpointThrottle.INTERVAL_PROPERTY, "5");
      org.junit.jupiter.api.Assertions.assertEquals(
          5, LedgerCheckpointThrottle.configuredIntervalSec());
    } finally {
      if (old == null) {
        System.clearProperty(LedgerCheckpointThrottle.INTERVAL_PROPERTY);
      } else {
        System.setProperty(LedgerCheckpointThrottle.INTERVAL_PROPERTY, old);
      }
    }
  }
}
