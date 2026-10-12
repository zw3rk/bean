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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.txsubmission2.TxIngestActivity;
import com.zw3rk.bean.node.perf.LiveMetrics.Snapshot;
import com.zw3rk.bean.node.perf.MetricsServer.GateGauges;
import com.zw3rk.bean.node.perf.MetricsServer.RejectionGauges;
import com.zw3rk.bean.observability.Cdf;
import org.junit.jupiter.api.Test;

/** #202: the VRF-key binding monitor counter is exported on /metrics, at zero when unused. */
final class Regression_202d_vrf_key_binding_monitor_counter_is_metric {

  private static Snapshot sample() {
    return new Snapshot(0, 0, 0, Cdf.EMPTY, Cdf.EMPTY, 0L);
  }

  @Test
  void counterIsRendered() {
    String text =
        MetricsServer.renderPrometheus(
            sample(),
            new TxIngestActivity(System::nanoTime),
            null,
            GateGauges.EMPTY,
            RejectionGauges.EMPTY,
            7L);
    assertTrue(
        text.contains("# TYPE bean_header_vrf_key_binding_monitor_mismatches_total counter"), text);
    assertTrue(text.contains("bean_header_vrf_key_binding_monitor_mismatches_total 7"), text);
  }

  @Test
  void familyIsPresentAtZeroByDefault() {
    String text = MetricsServer.renderPrometheus(sample());
    assertTrue(text.contains("bean_header_vrf_key_binding_monitor_mismatches_total 0"), text);
  }
}
