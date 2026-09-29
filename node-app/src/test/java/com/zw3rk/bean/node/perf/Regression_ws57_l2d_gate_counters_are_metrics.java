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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.txsubmission2.TxIngestActivity;
import com.zw3rk.bean.node.BlockValidator;
import com.zw3rk.bean.node.MultiPeerBranchLedgerGate;
import com.zw3rk.bean.node.perf.LiveMetrics.Snapshot;
import com.zw3rk.bean.node.perf.MetricsServer.GateGauges;
import com.zw3rk.bean.observability.Cdf;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * WS52 L2 (d) / WS57: {@code MultiPeerBranchLedgerGate}'s counters — including {@code
 * MONITOR_DROPPED} and {@code MONITOR_STALE}, which used to exist only as WARNING log lines — are
 * now exported on {@code /metrics} like the gate's other (validated/divergent/unavailable/ refused)
 * counters, through the same {@code Supplier}-per-scrape shape {@link MetricsServer.MempoolGauges}
 * already uses.
 */
final class Regression_ws57_l2d_gate_counters_are_metrics {

  private static Snapshot sample() {
    return new Snapshot(0, 0, 0, Cdf.EMPTY, Cdf.EMPTY, 0L);
  }

  @Test
  void prometheusRenderingHasTheGatesCounters() {
    GateGauges g = new GateGauges(3, 2, 1, 4, 1, 5, 6, 7, 8);
    String text =
        MetricsServer.renderPrometheus(sample(), new TxIngestActivity(System::nanoTime), null, g);

    assertTrue(text.contains("bean_multipeer_gate_validated_total 3"), text);
    assertTrue(text.contains("bean_multipeer_gate_divergent_total 2"), text);
    assertTrue(text.contains("bean_multipeer_gate_phase2_divergent_total 1"), text);
    assertTrue(text.contains("bean_multipeer_gate_unavailable_total 4"), text);
    assertTrue(text.contains("bean_multipeer_gate_refused_total 1"), text);
    assertTrue(
        text.contains(
            "bean_multipeer_gate_" + MultiPeerBranchLedgerGate.MONITOR_DROPPED + "_total 5"),
        text);
    assertTrue(
        text.contains(
            "bean_multipeer_gate_" + MultiPeerBranchLedgerGate.MONITOR_STALE + "_total 6"),
        text);
    assertTrue(text.contains("bean_multipeer_gate_monitor_judged_total 7"), text);
    assertTrue(text.contains("bean_multipeer_gate_monitor_worker_faults_total 8"), text);
  }

  @Test
  void noGateRendersEveryFamilyAtZeroNotAbsent() {
    // BEAN-ADR-20260817-09 applies here too: a gate that is not installed (single-peer follow, or
    // -Dcardano.bean.multipeer.ledgerGate=off) must not make its OWN series disappear.
    String text = MetricsServer.renderPrometheus(sample());
    assertTrue(text.contains("bean_multipeer_gate_validated_total 0"), text);
    assertTrue(
        text.contains(
            "bean_multipeer_gate_" + MultiPeerBranchLedgerGate.MONITOR_STALE + "_total 0"),
        text);
    assertEquals(0, GateGauges.of(null).validated());
  }

  @Test
  void offInstallsNoGateAndReadsAsEmpty() {
    BlockValidator validator = new BlockValidator(new HashMap<>(), null, -1);
    MultiPeerBranchLedgerGate gate =
        MultiPeerBranchLedgerGate.configure(validator, MultiPeerBranchLedgerGate.Mode.OFF, false);
    // OFF installs no gate at all (configure returns null) — GateGauges.of(null) is the family a
    // caller sees, exactly as the metrics wiring would for a single-peer / OFF boot.
    assertNull(gate);
    assertEquals(GateGauges.EMPTY, GateGauges.of(gate));
  }

  @Test
  void gateGaugesReadTheLiveGatesCounters() {
    BlockValidator validator = new BlockValidator(new HashMap<>(), null, -1);
    MultiPeerBranchLedgerGate gate =
        MultiPeerBranchLedgerGate.configure(
            validator, MultiPeerBranchLedgerGate.Mode.ENFORCE, false);
    // A block this gate cannot shape-decode reports STATE_UNAVAILABLE (synchronous under ENFORCE) —
    // no fixtures needed, any block it cannot decode exercises the same counter GateGauges reads.
    byte[] hash = new byte[32];
    byte[] garbage = new byte[] {9, 9, 9};
    com.zw3rk.bean.node.ReorgCoordinator.ForkBlock fork =
        new com.zw3rk.bean.node.ReorgCoordinator.ForkBlock(
            new com.zw3rk.bean.storage.ChainDb.Block(
                1, 1, hash, new byte[32], new byte[0], garbage),
            new com.zw3rk.bean.ledger.conway.LedgerPoint(1, hash),
            garbage);
    gate.validate(true, List.of(fork));
    assertEquals(
        1, GateGauges.of(gate).unavailable(), "GateGauges must read the live gate's count");
    gate.close();
  }
}
