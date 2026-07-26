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

import com.zw3rk.bean.observability.Cdf;
import com.zw3rk.bean.observability.jfr.BeanEventNames;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import jdk.jfr.consumer.RecordedEvent;

/**
 * {@code bean-perf machperf} — the per-machine performance analysis, bean's counterpart to locli
 * {@code MachPerf} (lode/plan/live-performance-framework.md §5). From a {@code .jfr} recording it
 * reduces the {@code bean.stage.Stage} adoption-stage timings to per-stage CDFs and folds in the
 * built-in JVM resource events that JFR captures for free (GC pauses, virtual-thread pinning) — the
 * data IOG collects with its bespoke {@code trace-resources}.
 */
public final class MachPerf {

  private MachPerf() {}

  static final String STAGE = BeanEventNames.STAGE;
  static final String GC_PAUSE = "jdk.GCPhasePause";
  static final String VT_PINNED = "jdk.VirtualThreadPinned";

  /**
   * Per-stage adoption CDFs plus the JVM resource summary (durations in nanoseconds). {@code
   * gcPauses} counts {@code jdk.GCPhasePause} events — GC pause <em>phases</em>, several per
   * collection on G1/ZGC — NOT the number of collections.
   */
  public record Report(Map<String, Cdf> stageNs, Cdf gcPauseNs, long gcPauses, long pinnedCount) {

    public String toJson() {
      StringBuilder b = new StringBuilder(256);
      b.append("{\"analysis\":\"machperf\",\"stagesMs\":{");
      boolean first = true;
      for (Map.Entry<String, Cdf> e : stageNs.entrySet()) {
        if (!first) {
          b.append(',');
        }
        first = false;
        Cdf c = e.getValue();
        b.append('"').append(e.getKey()).append("\":{\"count\":").append(c.count());
        b.append(",\"p50\":").append(ms(c.p50()));
        b.append(",\"p99\":").append(ms(c.p99()));
        b.append(",\"max\":").append(ms(c.max())).append('}');
      }
      b.append("},\"gcPauseMs\":{\"count\":").append(gcPauseNs.count());
      b.append(",\"p99\":").append(ms(gcPauseNs.p99()));
      b.append(",\"max\":").append(ms(gcPauseNs.max())).append('}');
      b.append(",\"gcPauses\":").append(gcPauses);
      b.append(",\"pinnedCount\":").append(pinnedCount).append('}');
      return b.toString();
    }

    public String toText() {
      StringBuilder b = new StringBuilder(256);
      b.append("machperf — per-stage adoption timing\n");
      b.append("  stage             count    p50ms    p99ms    maxms\n");
      for (Map.Entry<String, Cdf> e : stageNs.entrySet()) {
        Cdf c = e.getValue();
        b.append(
            String.format(
                Locale.ROOT,
                "  %-16s %5d %8.3f %8.3f %8.3f%n",
                e.getKey(),
                c.count(),
                ms(c.p50()),
                ms(c.p99()),
                ms(c.max())));
      }
      b.append(
          String.format(
              Locale.ROOT,
              "  resources: gc-pauses=%d (p99 %.3f ms, max %.3f ms)  vthread-pinned=%d",
              gcPauses,
              ms(gcPauseNs.p99()),
              ms(gcPauseNs.max()),
              pinnedCount));
      return b.toString();
    }

    private static double ms(double nanos) {
      return nanos / 1_000_000.0;
    }
  }

  /** Reduce a recording's events to the machine-performance report. */
  public static Report reduce(List<RecordedEvent> events) {
    Map<String, List<Long>> stages = new LinkedHashMap<>();
    List<Long> gcPauses = new ArrayList<>();
    long pinned = 0;
    for (RecordedEvent e : events) {
      switch (e.getEventType().getName()) {
        case STAGE -> {
          String stage = JfrFields.stringOrNull(e, "stage");
          if (stage != null) {
            stages
                .computeIfAbsent(stage, k -> new ArrayList<>())
                .add(JfrFields.durationNanosOr(e, "nanos", 0));
          }
        }
        case GC_PAUSE ->
            gcPauses.add(e.getDuration().toNanos()); // event's own duration = the pause
        case VT_PINNED -> pinned++;
        default -> {
          /* not a machperf input */
        }
      }
    }
    Map<String, Cdf> stageCdf = new LinkedHashMap<>();
    for (Map.Entry<String, List<Long>> e : stages.entrySet()) {
      stageCdf.put(e.getKey(), Cdf.of(e.getValue()));
    }
    return new Report(stageCdf, Cdf.of(gcPauses), gcPauses.size(), pinned);
  }
}
