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
package com.zw3rk.bean.benchmark.perf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Files;
import java.nio.file.Path;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.Recording;
import jdk.jfr.StackTrace;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;

/**
 * The defensive field accessors return defaults for absent (or wrong-shaped) fields instead of
 * throwing — so a recording from a different bean build (renamed/removed field) degrades gracefully
 * rather than aborting the whole analysis (live-perf framework, pass-4 robustness).
 */
final class JfrFieldsTest {

  /**
   * A foreign event standing in for "a bean.* event from another build" — only x + n, no slot etc.
   */
  @Name("bean.test.Probe")
  @StackTrace(false)
  static final class Probe extends Event {
    public String x;
    public long n;
  }

  @Test
  void defaultsForAbsentOrWrongShapedFieldsInsteadOfThrowing() throws Exception {
    Path jfr = Files.createTempFile("bean-fields", ".jfr");
    RecordedEvent e;
    try (Recording r = new Recording()) {
      r.enable("bean.test.Probe");
      r.start();
      Probe p = new Probe();
      p.x = "hi";
      p.n = 42;
      p.commit();
      r.stop();
      r.dump(jfr);
      e =
          RecordingFile.readAllEvents(jfr).stream()
              .filter(ev -> ev.getEventType().getName().equals("bean.test.Probe"))
              .findFirst()
              .orElseThrow();
    } finally {
      Files.deleteIfExists(jfr);
    }

    // Present fields read normally.
    assertEquals("hi", JfrFields.stringOrNull(e, "x"));
    assertEquals(42, JfrFields.longOr(e, "n", -1));
    // A present plain-long field read as a duration falls back to the raw long (no @Timespan).
    assertEquals(42, JfrFields.durationNanosOr(e, "n", 0));
    // Absent fields → the default, NOT an exception (the robustness guarantee).
    assertNull(JfrFields.stringOrNull(e, "blockHash"));
    assertEquals(-1, JfrFields.longOr(e, "slot", -1));
    assertEquals(0, JfrFields.durationNanosOr(e, "nanos", 0));
  }
}
