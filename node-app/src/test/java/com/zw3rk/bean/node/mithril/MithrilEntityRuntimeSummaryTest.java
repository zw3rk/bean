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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.MithrilEntityFlags.Mode;
import com.zw3rk.bean.node.mithril.MithrilMetrics.TimerName;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The periodic INFO summary carries the per (kind, timer) count, p50, p95 and max. */
final class MithrilEntityRuntimeSummaryTest {

  @TempDir Path dir;

  /** BeanLoggerFinder routes System.Logger to stdout (INFO) and stderr, so read the streams. */
  private static List<String> capture(Runnable body) {
    PrintStream oldOut = System.out;
    PrintStream oldErr = System.err;
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    PrintStream capture = new PrintStream(buf, true, StandardCharsets.UTF_8);
    System.setOut(capture);
    System.setErr(capture);
    try {
      body.run();
    } finally {
      System.setOut(oldOut);
      System.setErr(oldErr);
    }
    return List.of(buf.toString(StandardCharsets.UTF_8).split("\n"));
  }

  private static String summary(List<String> lines) {
    return lines.stream()
        .filter(l -> l.contains("mithril: entity counters"))
        .findFirst()
        .orElse("");
  }

  @Test
  void theSummaryLineCarriesTimerCountP50P95AndMax() {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.metrics = new MithrilMetrics(true);
    for (long ms = 1; ms <= 100; ms++) {
      // CSD is OFF here, so the run adds no sample of its own to this (kind, timer).
      h.metrics.recordDurationNanos(
          SignedEntityKind.CARDANO_STAKE_DISTRIBUTION,
          TimerName.BEACON_VISIBLE_TO_POST,
          Duration.ofMillis(ms).toNanos());
    }
    h.ctx(14_022_599);
    var p = h.runtime(new MithrilEntityFlags(Mode.SIGN, Mode.OFF, Mode.OFF, Mode.SIGN));
    h.nanos[0] += MithrilEntityRuntime.SUMMARY_INTERVAL_NANOS + 1;

    String line = summary(capture(p.runtime()::kick));

    assertTrue(line.contains("mithril: entity counters"), "the summary was logged: " + line);
    assertTrue(
        line.contains("CardanoStakeDistribution.BEACON_VISIBLE_TO_POST{n=100"),
        "timer count present: " + line);
    assertTrue(line.contains("p50=50.50ms"), line);
    assertTrue(line.contains("p95=95.05ms"), line);
    assertTrue(line.contains("max=100.00ms"), line);
  }

  @Test
  void aTimerWithoutSamplesIsNotListed() {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir); // timers disabled
    h.ctx(14_022_599);
    var p = h.runtime(new MithrilEntityFlags(Mode.SIGN, Mode.OFF, Mode.OFF, Mode.SIGN));
    h.nanos[0] += MithrilEntityRuntime.SUMMARY_INTERVAL_NANOS + 1;

    String line = summary(capture(p.runtime()::kick));

    assertTrue(line.contains("mithril: entity counters"), line);
    assertFalse(line.contains("{n="), line);
  }
}
