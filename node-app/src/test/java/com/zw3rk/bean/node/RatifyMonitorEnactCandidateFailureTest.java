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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * PARAM-RESTORE phase 1: when the RATIFY candidate for a boundary cannot be computed, {@link
 * RatifyMonitor#enactedIdsForEpoch} still answers empty (unchanged), but the failure is now counted
 * and logged, and the governed-parameter sink is not called, so the schedule keeps the entry it
 * had. Before this, the boundary was skipped without a trace.
 */
final class RatifyMonitorEnactCandidateFailureTest {

  private static final byte[] PPARAMS = HexFormat.of().parseHex("8D000000000000000000000000820A00");

  private static RatifyMonitor monitor(EpochSchedule epochs, Supplier<GovState> liveGov) {
    return new RatifyMonitor(
        epochs,
        1000,
        GovRelation.ROOT,
        liveGov,
        () -> VoteDelegationState.EMPTY,
        (Credential c) -> 0L,
        Map::of,
        () -> PPARAMS,
        epoch ->
            new Inputs(
                new DRepStakeDistribution(Map.of()),
                cred -> false,
                List.of(),
                0L,
                new CommitteeState(List.of(), Ratio.ZERO, false, false),
                id -> 1_000_000L,
                GovernanceEnactment.UNBOUNDED_TREASURY));
  }

  @Test
  void aCandidateThatThrowsIsCountedLoggedAndStillAnswersEmpty() {
    EpochSchedule epochs = EpochSchedule.forNetwork("preview");
    RatifyMonitor m =
        monitor(
            epochs,
            () -> {
              throw new IllegalStateException("boom");
            });
    List<Long> delivered = new ArrayList<>();
    m.setEnactedParameterUpdatesSink((epoch, updates) -> delivered.add(epoch));
    assertEquals(0L, m.enactCandidateFailures());

    ByteArrayOutputStream err = new ByteArrayOutputStream();
    PrintStream saved = System.err;
    List<?> ids;
    try {
      System.setErr(new PrintStream(err, true));
      ids = m.enactedIdsForEpoch(1001);
    } finally {
      System.setErr(saved);
    }

    assertTrue(ids.isEmpty(), "the return value is unchanged: empty");
    assertEquals(1L, m.enactCandidateFailures());
    assertTrue(delivered.isEmpty(), "the sink is not called, so the schedule keeps its entry");
    String log = err.toString();
    assertTrue(log.contains("candidate for epoch 1001 failed"), log);
    assertTrue(log.contains("boom"), log);
    m.enactedIdsForEpoch(1002);
    assertEquals(2L, m.enactCandidateFailures(), "one per failed boundary");
  }

  @Test
  void aCandidateThatSucceedsIsNotCountedAndDeliversToTheSink() {
    EpochSchedule epochs = EpochSchedule.forNetwork("preview");
    RatifyMonitor m = monitor(epochs, () -> GovState.EMPTY);
    List<Long> delivered = new ArrayList<>();
    m.setEnactedParameterUpdatesSink((epoch, updates) -> delivered.add(epoch));

    ByteArrayOutputStream err = new ByteArrayOutputStream();
    PrintStream saved = System.err;
    try {
      System.setErr(new PrintStream(err, true));
      m.enactedIdsForEpoch(1001);
    } finally {
      System.setErr(saved);
    }

    assertEquals(0L, m.enactCandidateFailures());
    assertEquals(List.of(1001L), delivered, "an empty enactment is still delivered (clears)");
    assertTrue(!err.toString().contains("failed"), err.toString());
  }

  @Test
  void aThrowingParameterUpdatesSinkIsCountedLoggedAndStillReturnsIds() {
    EpochSchedule epochs = EpochSchedule.forNetwork("preview");
    RatifyMonitor m = monitor(epochs, () -> GovState.EMPTY);
    m.setEnactedParameterUpdatesSink(
        (epoch, updates) -> {
          throw new IllegalArgumentException("schedule rejected update");
        });

    ByteArrayOutputStream err = new ByteArrayOutputStream();
    PrintStream saved = System.err;
    List<?> ids;
    try {
      System.setErr(new PrintStream(err, true));
      ids = m.enactedIdsForEpoch(1001);
    } finally {
      System.setErr(saved);
    }

    assertTrue(ids.isEmpty(), "deposit-return enacted ids are still answered");
    assertEquals(
        1L,
        m.enactCandidateFailures(),
        "a failed sink delivery leaves the schedule incomplete and must be counted");
    String log = err.toString();
    assertTrue(log.contains("enacted parameter updates for epoch 1001 not delivered"), log);
    assertTrue(log.contains("schedule rejected update"), log);
  }

  /** C4: counted per boundary: a re-crossing (reorg, refold) of a failed epoch is not counted again. */
  @Test
  void aRecrossingOfTheSameFailedBoundaryIsCountedOnce() {
    RatifyMonitor m =
        monitor(
            EpochSchedule.forNetwork("preview"),
            () -> {
              throw new IllegalStateException("boom");
            });
    m.enactedIdsForEpoch(1001);
    m.enactedIdsForEpoch(1001);
    m.enactedParameterUpdatesForEpoch(1001); // σ's path asks for the same boundary
    assertEquals(1L, m.enactCandidateFailures(), "one boundary, one count");
    m.enactedIdsForEpoch(1002);
    assertEquals(2L, m.enactCandidateFailures());
  }

  /** C4: σ's path (enactedParameterUpdatesForEpoch) no longer swallows the throw silently. */
  @Test
  void theSigmaPathCountsAndLogsAFailedCandidate() {
    RatifyMonitor m =
        monitor(
            EpochSchedule.forNetwork("preview"),
            () -> {
              throw new IllegalStateException("sigma-boom");
            });
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    PrintStream saved = System.err;
    List<byte[]> updates;
    try {
      System.setErr(new PrintStream(err, true));
      updates = m.enactedParameterUpdatesForEpoch(1001);
    } finally {
      System.setErr(saved);
    }
    assertTrue(updates.isEmpty(), "the answer stays empty");
    assertEquals(1L, m.enactCandidateFailures());
    assertTrue(err.toString().contains("sigma-boom"), err.toString());
  }

  /** C4: a node with no governed schedule (non-Leios) still exports the candidate-failure counter. */
  @Test
  void theCounterIsExportedWithoutAScheduleToo() {
    RatifyMonitor m =
        monitor(
            EpochSchedule.forNetwork("preview"),
            () -> {
              throw new IllegalStateException("boom");
            });
    m.enactedIdsForEpoch(1001);
    ParamScheduleAuthority.exportCandidateFailures(m);
    String metrics = com.zw3rk.bean.node.perf.MetricsSections.shared().render();
    assertTrue(metrics.contains("bean_ratify_enact_candidate_failed_total 1"), metrics);
    assertTrue(!metrics.contains("bean_param_schedule_authoritative"), metrics);
  }
}
