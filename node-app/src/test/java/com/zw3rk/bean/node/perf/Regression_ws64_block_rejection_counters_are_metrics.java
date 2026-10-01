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
package com.zw3rk.bean.node.perf;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.txsubmission2.TxIngestActivity;
import com.zw3rk.bean.node.perf.LiveMetrics.Snapshot;
import com.zw3rk.bean.node.perf.MetricsServer.RejectionGauges;
import com.zw3rk.bean.observability.Cdf;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * WS64 item 4: the single-peer follow's per-cause block-path rejection counters ({@code
 * RejectedBlockForensics.rejectionCountsByCause()}) are exported on {@code /metrics} next to the
 * multi-peer gate counters (WS57 L2d), through the same {@code Supplier}-per-scrape shape.
 */
final class Regression_ws64_block_rejection_counters_are_metrics {

  private static Snapshot sample() {
    return new Snapshot(0, 0, 0, Cdf.EMPTY, Cdf.EMPTY, 0L);
  }

  @Test
  void prometheusRenderingHasOneSeriesPerCause() {
    RejectionGauges g =
        RejectionGauges.of(Map.of("TREASURY_VALUE", 3L, "PHASE1_BASELINE", 1L, "HEADER", 7L));
    String text =
        MetricsServer.renderPrometheus(
            sample(), new TxIngestActivity(System::nanoTime), null, null, g);

    assertTrue(text.contains("# TYPE bean_block_rejections_total counter"), text);
    assertTrue(text.contains("bean_block_rejections_total{rule=\"TREASURY_VALUE\"} 3"), text);
    assertTrue(text.contains("bean_block_rejections_total{rule=\"PHASE1_BASELINE\"} 1"), text);
    assertTrue(text.contains("bean_block_rejections_total{rule=\"HEADER\"} 7"), text);
  }

  @Test
  void noRejectionsYetDeclaresTheFamilyWithNoSeries() {
    String text = MetricsServer.renderPrometheus(sample());
    assertTrue(text.contains("# HELP bean_block_rejections_total"), text);
    assertTrue(text.contains("# TYPE bean_block_rejections_total counter"), text);
    assertFalse(
        text.contains("{rule="),
        "no cause has rejected yet, so no series — only the header: " + text);
  }

  @Test
  void ofNullOrEmptyMapIsEmpty() {
    assertTrue(RejectionGauges.of(null).byCause().isEmpty());
    assertTrue(RejectionGauges.of(Map.of()).byCause().isEmpty());
    assertTrue(RejectionGauges.EMPTY.byCause().isEmpty());
  }
}
