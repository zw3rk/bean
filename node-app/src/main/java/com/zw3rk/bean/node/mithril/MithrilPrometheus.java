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

import com.zw3rk.bean.observability.Cdf;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;

/**
 * The Mithril entities' Prometheus text for {@code /metrics} (plan section 10 item 3): the runtime
 * counters (hold, skew, guard, fault, post-seal and error counters), the aggregator response
 * buckets, the shadow verdicts, the per-entity enabled gauge and, when the timers are on, the timer
 * quantiles in seconds. The rollout gates in plan section 2 read these series.
 */
final class MithrilPrometheus {

  private MithrilPrometheus() {}

  static String render(
      Map<String, Long> counters, MithrilMetrics metrics, Predicate<SignedEntityKind> enabled) {
    StringBuilder sb = new StringBuilder();
    sb.append("# TYPE bean_mithril_entity_events_total counter\n");
    new TreeMap<>(counters)
        .forEach(
            (name, n) ->
                sb.append("bean_mithril_entity_events_total{name=\"")
                    .append(label(name))
                    .append("\"} ")
                    .append(n)
                    .append('\n'));
    sb.append("# TYPE bean_mithril_responses_total counter\n");
    sb.append("# TYPE bean_mithril_shadow_total counter\n");
    sb.append("# TYPE bean_mithril_entity_enabled gauge\n");
    StringBuilder timers = new StringBuilder("# TYPE bean_mithril_timer_seconds summary\n");
    for (SignedEntityKind kind : SignedEntityKind.values()) {
      String k = label(kind.wireTag());
      for (MithrilMetrics.ResponseBucket b : MithrilMetrics.ResponseBucket.values()) {
        sb.append("bean_mithril_responses_total{kind=\"")
            .append(k)
            .append("\",bucket=\"")
            .append(b)
            .append("\"} ")
            .append(metrics.responseCount(kind, b))
            .append('\n');
      }
      for (ShadowComparator.Verdict v : ShadowComparator.Verdict.values()) {
        sb.append("bean_mithril_shadow_total{kind=\"")
            .append(k)
            .append("\",verdict=\"")
            .append(v)
            .append("\"} ")
            .append(metrics.shadowCount(kind, v))
            .append('\n');
      }
      sb.append("bean_mithril_entity_enabled{kind=\"")
          .append(k)
          .append("\"} ")
          .append(enabled.test(kind) ? 1 : 0)
          .append('\n');
      for (MithrilMetrics.TimerName t : MithrilMetrics.TimerName.values()) {
        Cdf c = metrics.timerSnapshot(kind, t);
        if (c.count() == 0) {
          continue;
        }
        String base = "{kind=\"" + k + "\",timer=\"" + t + "\"";
        timers.append("bean_mithril_timer_seconds").append(base).append(",quantile=\"0.5\"} ");
        timers.append(seconds(c.p50())).append('\n');
        timers.append("bean_mithril_timer_seconds").append(base).append(",quantile=\"0.95\"} ");
        timers.append(seconds(c.percentile(0.95))).append('\n');
        timers.append("bean_mithril_timer_seconds").append(base).append(",quantile=\"1\"} ");
        timers.append(seconds(c.max())).append('\n');
        timers
            .append("bean_mithril_timer_seconds_count")
            .append(base)
            .append("} ")
            .append(c.count())
            .append('\n');
      }
    }
    return sb.append(timers).toString();
  }

  private static String seconds(double nanos) {
    return String.format(Locale.ROOT, "%.6f", nanos / 1e9);
  }

  /** Counter names and wire tags are plain identifiers; anything else is made label-safe. */
  private static String label(String s) {
    return s.replace("\\", "_").replace("\"", "_").replace("\n", "_");
  }
}
