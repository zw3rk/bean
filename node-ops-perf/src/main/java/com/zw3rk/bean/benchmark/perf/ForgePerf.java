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
import java.util.List;
import java.util.Locale;
import jdk.jfr.consumer.RecordedEvent;

/**
 * {@code bean-perf forge} — the forge-timeliness analysis (lode/plan/live-performance-framework.md
 * §0/§8 D9). From the {@code bean.forge.*} events it reports how many slots the node led, how many
 * blocks it forged, the distribution of the first-byte delay (slot start → forged bytes), and how
 * many forges were "late" (a proxy for blocks at risk of losing a slot battle by propagating
 * slowly).
 */
public final class ForgePerf {

  private ForgePerf() {}

  static final String LEADERSHIP = BeanEventNames.FORGE_LEADERSHIP;
  static final String FORGED = BeanEventNames.FORGE_FORGED;

  /** A forge later than this (ms after slot start) is flagged "late". */
  static final long LATE_MS = 1000;

  /**
   * Forge-timeliness summary (first-byte delay in milliseconds). {@code slotsEvaluated} is the
   * number of slots the producer assessed (one {@code Leadership} event each) — NOT slots led;
   * {@code forgedCount} is the blocks actually produced, so {@code forgedCount/slotsEvaluated} is
   * the forge-success ratio.
   */
  public record Report(
      long slotsEvaluated, long forgedCount, long lateForgeCount, Cdf firstByteDelayMs) {

    public String toJson() {
      return String.format(
          Locale.ROOT,
          "{\"analysis\":\"forge\",\"slotsEvaluated\":%d,\"forged\":%d,\"late\":%d,"
              + "\"firstByteDelayMs\":{\"count\":%d,\"p50\":%.0f,\"p99\":%.0f,\"max\":%.0f}}",
          slotsEvaluated,
          forgedCount,
          lateForgeCount,
          firstByteDelayMs.count(),
          firstByteDelayMs.p50(),
          firstByteDelayMs.p99(),
          firstByteDelayMs.max());
    }

    public String toText() {
      return String.format(
          Locale.ROOT,
          "forge — %d slot(s) evaluated, forged %d block(s), %d late (>%dms)%n"
              + "  first-byte delay: p50 %.0fms  p99 %.0fms  max %.0fms",
          slotsEvaluated,
          forgedCount,
          lateForgeCount,
          LATE_MS,
          firstByteDelayMs.p50(),
          firstByteDelayMs.p99(),
          firstByteDelayMs.max());
    }
  }

  /** Reduce a recording's forge events to the timeliness report. */
  public static Report reduce(List<RecordedEvent> events) {
    long slotsEvaluated = 0;
    long forged = 0;
    long late = 0;
    List<Long> delays = new ArrayList<>();
    for (RecordedEvent e : events) {
      switch (e.getEventType().getName()) {
        case LEADERSHIP -> slotsEvaluated++;
        case FORGED -> {
          forged++;
          long d = JfrFields.longOr(e, "firstByteDelayMs", -1);
          if (d >= 0) { // drop a negative/absent delay (clock skew or a foreign event), not latency
            delays.add(d);
            if (d > LATE_MS) {
              late++;
            }
          }
        }
        default -> {
          /* not a forge event */
        }
      }
    }
    return new Report(slotsEvaluated, forged, late, Cdf.of(delays));
  }
}
