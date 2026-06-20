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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Structured reject telemetry + the divergence-rate alarm (HE-E1). */
final class RejectTelemetryTest {

  @Test
  void emitsAStructuredParseableLine() {
    List<String> lines = new ArrayList<>();
    RejectTelemetry t = new RejectTelemetry(0, lines::add, msg -> {});
    t.record(RejectTelemetry.Layer.HEADER, "tampered-kes-signature", 4242, "abcd", "peer1", true);
    assertEquals(1, lines.size());
    String line = lines.get(0);
    assertTrue(line.startsWith("bean.reject "), line);
    assertTrue(line.contains("layer=header"), line);
    assertTrue(line.contains("verdict=tampered-kes-signature"), line);
    assertTrue(line.contains("slot=4242"), line);
    assertTrue(line.contains("id=abcd"), line);
    assertTrue(line.contains("peer=peer1"), line);
    assertTrue(line.contains("mode=enforce"), line);
  }

  @Test
  void monitorModeIsLabelledDistinctlyFromEnforce() {
    List<String> lines = new ArrayList<>();
    RejectTelemetry t = new RejectTelemetry(0, lines::add, msg -> {});
    t.record(RejectTelemetry.Layer.PHASE1, "ValueNotConservedUTxO", 7, "ff", "-", false);
    assertTrue(lines.get(0).contains("mode=monitor"), lines.get(0));
  }

  @Test
  void alarmFiresOnceWhenTheRateCrossesTheThreshold() {
    List<String> alarms = new ArrayList<>();
    RejectTelemetry t = new RejectTelemetry(3, line -> {}, alarms::add);
    t.record(RejectTelemetry.Layer.PHASE2, "error-term", 1, "a", "-", false);
    t.record(RejectTelemetry.Layer.PHASE2, "error-term", 2, "b", "-", false);
    assertFalse(t.alarmed(), "below threshold: no alarm");
    assertEquals(0, alarms.size());

    t.record(RejectTelemetry.Layer.PHASE2, "error-term", 3, "c", "-", false); // crosses 3
    assertTrue(t.alarmed(), "threshold crossed: alarm fires");
    assertEquals(1, alarms.size());

    t.record(RejectTelemetry.Layer.PHASE2, "error-term", 4, "d", "-", false);
    assertEquals(1, alarms.size(), "alarm fires once until reset, not on every event");
    assertEquals(4, t.total());

    t.resetAlarm();
    assertFalse(t.alarmed(), "reset re-arms the alarm");
  }

  @Test
  void thresholdZeroDisablesTheAlarm() {
    List<String> alarms = new ArrayList<>();
    RejectTelemetry t = new RejectTelemetry(0, line -> {}, alarms::add);
    for (int i = 0; i < 100; i++) {
      t.record(RejectTelemetry.Layer.HEADER, "x", i, "h", "-", true);
    }
    assertFalse(t.alarmed());
    assertEquals(0, alarms.size());
  }
}
