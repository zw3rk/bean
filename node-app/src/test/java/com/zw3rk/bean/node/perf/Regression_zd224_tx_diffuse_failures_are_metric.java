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
import com.zw3rk.bean.node.relay.TxDiffuseFailures;
import com.zw3rk.bean.observability.Cdf;
import org.junit.jupiter.api.Test;

/** ZD224: tx-diffuse failures by cause are exported, the family present even at zero. */
final class Regression_zd224_tx_diffuse_failures_are_metric {

  private static String render() {
    return MetricsServer.renderPrometheus(
        new Snapshot(0, 0, 0, Cdf.EMPTY, Cdf.EMPTY, 0L),
        new TxIngestActivity(System::nanoTime),
        null,
        null);
  }

  @Test
  void theFamilyIsPresentAndCountsByCause() {
    assertTrue(render().contains("# TYPE bean_n2n_tx_diffuse_failures_total counter"));
    TxDiffuseFailures.shared().record("zd224-metric-peer", new ArithmeticException("x"));
    String text = render();
    assertTrue(
        text.contains("bean_n2n_tx_diffuse_failures_total{cause=\"ArithmeticException\"} "),
        text);
  }
}
