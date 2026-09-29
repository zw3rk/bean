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
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.Point;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * WS52 L1 / WS57: {@code RatifyMonitor.installPulserSidecar} put the decoded relation into the
 * freeze it stores, but left the monitor's OWN {@code relation} field (threaded forward by {@code
 * applyBlock}: {@code relation = outcome.enacted()}, and otherwise stuck at the constructor's
 * {@code initialRelation} — always {@link GovRelation#ROOT} on a TRUST resume) untouched. Two paths
 * never reach the line that would have corrected it: a tally throw at the very next boundary, and a
 * missing-pulser boundary's later self-heal capture — both bake the stale {@code ROOT} into a
 * freeze carried forward forever, so a chained governance action never ratifies again on a resumed
 * node while the never-restarted network keeps enacting normally.
 *
 * <p>{@link RatifyMonitor#noEnactment} (returned by {@link RatifyMonitor#candidateForEpoch} when a
 * later boundary finds no prior pulser frozen — the missing-pulser path) returns the monitor's OWN
 * {@code relation} field directly, with no freeze in the way, so it is the simplest window onto
 * whether that field itself was restored.
 */
final class Regression_ws57_l1_trust_resume_restores_relation {

  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);
  private static final long BOOTSTRAP_EPOCH = 1L;
  private static final long E = 5L;

  @Test
  void aTrustResumeRestoresTheMonitorsOwnRelationNotJustTheFreeze() {
    GovActionId committeeAction = new GovActionId(filled(32, 0xAA), 0);
    GovRelation enacted =
        new GovRelation(
            java.util.Optional.of(committeeAction),
            java.util.Optional.empty(),
            java.util.Optional.empty(),
            java.util.Optional.empty());
    Point settled = Point.at(EPOCHS.firstSlotOf(E) + 10, filled(32, 1));

    // The never-restarted node: its era-entry pulser already carries the enacted relation (as a
    // real boundary's `relation = outcome.enacted()` would).
    RatifyMonitor writer = monitor();
    writer.seedEmptyEraEntryPulser(E, new byte[0], enacted);
    byte[] payload = writer.exportPulserSidecar(settled).orElseThrow();

    // The TRUST resume: a fresh monitor (initialRelation = ROOT, as production always constructs
    // one) that installs the same sidecar.
    RatifyMonitor resumed = monitor();
    assertTrue(resumed.installPulserSidecar(settled, payload));

    // A later boundary with no prior pulser frozen (missingPriorPulser) returns noEnactment(),
    // which carries the monitor's OWN `relation` field with no freeze in the way.
    RatifyLoop.Outcome outcome = resumed.candidateForEpoch(E + 5);
    assertEquals(
        enacted,
        outcome.enacted(),
        "the resumed monitor's own relation must be the installed freeze's root, not ROOT");
  }

  private static RatifyMonitor monitor() {
    return RatifyMonitor.pointAware(
        EPOCHS,
        BOOTSTRAP_EPOCH,
        GovRelation.ROOT,
        () -> GovState.EMPTY,
        () -> VoteDelegationState.restore(Map.of(), Set.of()),
        cred -> 0L,
        Map::of,
        () -> new byte[0],
        epoch ->
            new Inputs(
                new DRepStakeDistribution(Map.of()),
                cred -> false,
                List.of(),
                0L,
                new CommitteeState(List.of(), Ratio.ZERO, false, false),
                id -> Long.MAX_VALUE,
                GovernanceEnactment.UNBOUNDED_TREASURY),
        (epoch, pp) -> {},
        (point, outcome) -> {});
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
