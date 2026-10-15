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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.txsubmission2.TxIngestActivity;
import com.zw3rk.bean.node.perf.LiveMetrics.Snapshot;
import com.zw3rk.bean.node.perf.MetricsServer.GateGauges;
import com.zw3rk.bean.observability.Cdf;
import org.junit.jupiter.api.Test;

/**
 * X20 (the b095 review): the multi-peer gate's count of candidates not judged in full because a
 * block certifies an Endorser Block whose closure was not held ({@code
 * MultiPeerBranchLedgerGate#closureHeldBackBranches}) is on {@code /metrics}, next to the gate's
 * other counters, and reads zero rather than absent when no gate is installed. That the gauge reads
 * the live gate is pinned in {@code Regression_x20_forward_judge_threads_certified_closures}.
 */
final class Regression_x20_closure_held_back_is_a_metric {

  private static Snapshot sample() {
    return new Snapshot(0, 0, 0, Cdf.EMPTY, Cdf.EMPTY, 0L);
  }

  @Test
  void theClosureHeldBackCountIsRendered() {
    GateGauges g = new GateGauges(3, 2, 1, 4, 1, 5, 6, 7, 8, 9);
    String text =
        MetricsServer.renderPrometheus(sample(), new TxIngestActivity(System::nanoTime), null, g);

    assertTrue(text.contains("bean_multipeer_gate_closure_held_back_total 9"), text);
    assertTrue(text.contains("bean_multipeer_gate_monitor_worker_faults_total 8"), text);
  }

  @Test
  void noGateRendersItAtZeroNotAbsent() {
    assertTrue(
        MetricsServer.renderPrometheus(sample())
            .contains("bean_multipeer_gate_closure_held_back_total 0"));
    assertEquals(0, GateGauges.EMPTY.closureHeldBack());
    assertEquals(GateGauges.EMPTY, new GateGauges(0, 0, 0, 0, 0, 0, 0, 0, 0, 0));
  }
}
