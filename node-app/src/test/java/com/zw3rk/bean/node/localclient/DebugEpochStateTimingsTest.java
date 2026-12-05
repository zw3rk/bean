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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * The tag-8 phase timers are default-off: a disabled sample records nothing and costs no time
 * calls, while an enabled sample records its path, phases, entry count and bytes.
 */
final class DebugEpochStateTimingsTest {

  /** (-) default-off: a sample with the property unset records nothing. */
  @Test
  void disabledSampleRecordsNothing() {
    System.clearProperty(DebugEpochStateTimings.PROPERTY);
    DebugEpochStateTimings.Measurement before = DebugEpochStateTimings.lastMeasurement();
    DebugEpochStateTimings.Sample sample = DebugEpochStateTimings.start("serve");
    sample.gathered();
    sample.scanned(7L);
    sample.finish(9L);
    assertTrue(
        DebugEpochStateTimings.lastMeasurement() == before,
        "a disabled sample must not record a measurement");
  }

  /** (+) enabled: the full phase walk records path, non-negative phases, entries and bytes. */
  @Test
  void enabledSampleRecordsPhasesEntriesAndBytes() {
    System.setProperty(DebugEpochStateTimings.PROPERTY, "true");
    try {
      DebugEpochStateTimings.Sample sample = DebugEpochStateTimings.start("serveStreamed");
      sample.gathered();
      sample.scanned(123L);
      sample.finish(456L);
      DebugEpochStateTimings.Measurement m = DebugEpochStateTimings.lastMeasurement();
      assertEquals("serveStreamed", m.path());
      assertTrue(m.gatherNanos() >= 0, "gather phase is non-negative");
      assertTrue(m.scanNanos() >= 0, "scan phase is non-negative");
      assertTrue(m.finishNanos() >= 0, "finish phase is non-negative");
      assertEquals(123L, m.entries());
      assertEquals(456L, m.bytes());
    } finally {
      System.clearProperty(DebugEpochStateTimings.PROPERTY);
    }
  }
}
