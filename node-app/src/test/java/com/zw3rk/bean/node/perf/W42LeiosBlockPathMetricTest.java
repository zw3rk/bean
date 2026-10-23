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

/** W42-5-R2: the block-path ExUnits and invalid-arm counts are on /metrics. */
final class W42LeiosBlockPathMetricTest {

  private static Snapshot sample() {
    return new Snapshot(0, 0, 0, Cdf.EMPTY, Cdf.EMPTY, 0L);
  }

  @Test
  void countersAreRendered() {
    String text =
        MetricsServer.renderPrometheus(
            sample(),
            new TxIngestActivity(System::nanoTime),
            null,
            GateGauges.EMPTY,
            RejectionGauges.EMPTY,
            0L,
            0L,
            4L,
            2L);
    assertTrue(text.contains("# TYPE bean_leios_subtx_exunits_total counter"), text);
    assertTrue(text.contains("bean_leios_subtx_exunits_total 4"), text);
    assertTrue(text.contains("# TYPE bean_leios_invalid_arm_total counter"), text);
    assertTrue(text.contains("bean_leios_invalid_arm_total 2"), text);
  }

  @Test
  void familiesArePresentAtZeroByDefault() {
    String text = MetricsServer.renderPrometheus(sample());
    assertTrue(text.contains("bean_leios_subtx_exunits_total 0"), text);
    assertTrue(text.contains("bean_leios_invalid_arm_total 0"), text);
  }
}
