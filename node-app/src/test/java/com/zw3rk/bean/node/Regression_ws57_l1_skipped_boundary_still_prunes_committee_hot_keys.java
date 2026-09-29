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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * WS52 L1 / WS57: {@code onOutcome} bundles two independent effects — {@code pruneRatified} (needs
 * a real RATIFY outcome) and the committee-hot-key prune (upstream {@code
 * Conway/Rules/Epoch.hs:345-347}, {@code updateCommitteeState :423-427}, which needs only the
 * CURRENT committee). A boundary whose tally is skipped ({@code applyBlock}'s missing-prior-pulser
 * branch, or a tally throw) never called {@code onOutcome} at all, so it silently skipped the
 * hot-key prune too — even though nothing about that prune depends on the skipped outcome. A
 * member's stale hot key could then linger in the committee's hot-key map until some LATER boundary
 * happened to tally successfully.
 */
final class Regression_ws57_l1_skipped_boundary_still_prunes_committee_hot_keys {

  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);
  private static final long BOOTSTRAP_EPOCH = 1L; // firstEpoch = 2

  @Test
  void aMissingPriorPulserBoundaryStillPrunesCommitteeHotKeys() {
    List<LedgerPoint> pruned = new ArrayList<>();
    RatifyMonitor monitor = monitor();
    monitor.setPruneCommitteeHotKeysOnSkip(pruned::add);

    // Epoch 5 is past firstEpoch(2) and no freeze(4) was ever stored: missingPriorPulser(5) is
    // true, so applyBlock takes the "no pulser frozen" branch and never calls onOutcome.
    LedgerPoint boundary = point(5, 10);
    monitor.applyBlock(boundary, new byte[0]);

    assertEquals(
        1, monitor.missingPulserEpochs(), "fixture: the boundary hit the missing-pulser branch");
    assertEquals(
        List.of(boundary),
        pruned,
        "the committee hot-key prune must still run on a boundary that skips onOutcome");
  }

  @Test
  void aBoundaryThatDoesReachOnOutcomeDoesNotAlsoRunTheSkipHook() {
    // Sanity: the skip hook is for the SKIPPED path only. The normal (WS48) onOutcome path already
    // prunes hot keys itself; double-pruning on every ordinary boundary is not what this hook is
    // for, even though pruneCommitteeHotKeys itself is idempotent. The snapshot's own decoded
    // answer for the first monitored epoch takes candidateForEpoch's no-tally branch (never calls
    // GovernanceEnactment.enactForEpoch), so onOutcome runs normally without needing a real pulser.
    List<LedgerPoint> pruned = new ArrayList<>();
    RatifyMonitor monitor = monitor();
    monitor.setPruneCommitteeHotKeysOnSkip(pruned::add);
    // applyBlock's success path re-decodes the outcome's pparams (Enact.protocolVersionOf) even for
    // a seeded snapshot outcome, so this needs a real decodable array, not an empty placeholder.
    monitor.seedSnapshotOutcome(
        2, new RatifyLoop.Outcome(pparams(), GovRelation.ROOT, List.of(), List.of()));

    LedgerPoint boundary = point(2, 10); // firstEpoch itself: the seeded outcome answers it
    monitor.applyBlock(boundary, new byte[0]);

    assertEquals(0, monitor.missingPulserEpochs(), "fixture: this boundary tallies normally");
    assertEquals(0, monitor.skippedEnactments(), "fixture: the boundary did not throw");
    assertEquals(List.of(), pruned, "the normal path must not also invoke the skip-only hook");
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

  /** A minimal decodable Conway pparams array (31 fields), for {@code Enact.protocolVersionOf}. */
  private static byte[] pparams() {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(10).writeUInt(0);
      } else if (i == 22) {
        w.writeArrayHeader(5);
        for (int k = 0; k < 5; k++) {
          w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(2);
        }
      } else if (i == 23) {
        w.writeArrayHeader(10);
        for (int k = 0; k < 10; k++) {
          w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(2);
        }
      } else {
        w.writeUInt(0);
      }
    }
    return w.toByteArray();
  }

  private static LedgerPoint point(long epoch, long slotOffset) {
    byte[] hash = new byte[32];
    hash[0] = (byte) epoch;
    hash[1] = (byte) slotOffset;
    return new LedgerPoint(
        EPOCHS.shelleyFirstSlot()
            + (epoch - EPOCHS.shelleyFirstEpoch()) * EPOCHS.shelleyEpochLength()
            + slotOffset,
        hash);
  }
}
