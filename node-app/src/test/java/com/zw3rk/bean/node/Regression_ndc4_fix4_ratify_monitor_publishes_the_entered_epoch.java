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
import com.zw3rk.bean.network.protocols.Point;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.Test;

/**
 * NDC-B18 fix4: the RATIFY monitor tells {@code LiveCommittee.enteredEpoch} (through {@link
 * RatifyMonitor#setEnteredEpochSink}) which epoch it has entered, at every place it writes its last
 * monitored epoch, and only AFTER the boundary work of that epoch (the adoption of the enacted
 * committee and the hot-key prune): the committee view of a point past the published epoch is
 * {@code BOUNDARY_PENDING}, so the publication must not run ahead of the work it vouches for.
 */
final class Regression_ndc4_fix4_ratify_monitor_publishes_the_entered_epoch {

  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);
  private static final long BOOTSTRAP_EPOCH = 1L; // firstEpoch = 2

  /** Everything the monitor's hooks and the sink saw, in order. */
  private final List<String> events = new ArrayList<>();

  private RatifyMonitor armed(BiConsumer<LedgerPoint, RatifyLoop.Outcome> onOutcome) {
    RatifyMonitor monitor =
        RatifyMonitor.pointAware(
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
            onOutcome);
    monitor.setPruneCommitteeHotKeysOnSkip(point -> events.add("prune"));
    monitor.setEnteredEpochSink(epoch -> events.add("entered:" + epoch));
    return monitor;
  }

  /** (+) The success path: the adoption (onOutcome) runs first, the epoch is published after. */
  @Test
  void aTalliedBoundaryPublishesItsEpochAfterTheAdoption() {
    RatifyMonitor monitor = armed((point, outcome) -> events.add("onOutcome"));
    monitor.seedSnapshotOutcome(
        2, new RatifyLoop.Outcome(pparams(), GovRelation.ROOT, List.of(), List.of()));

    monitor.applyBlock(point(2, 10), new byte[0]);

    assertEquals(List.of("onOutcome", "entered:2"), events);
  }

  /** (+) A boundary without a prior pulser still prunes, and only then publishes. */
  @Test
  void aMissingPulserBoundaryPublishesItsEpochAfterThePrune() {
    RatifyMonitor monitor = armed((point, outcome) -> events.add("onOutcome"));

    monitor.applyBlock(point(5, 10), new byte[0]);

    assertEquals(List.of("prune", "entered:5"), events);
  }

  /** (+) A boundary whose adoption threw publishes after the skip-path prune as well. */
  @Test
  void aBoundaryThatThrewPublishesItsEpochAfterThePrune() {
    RatifyMonitor monitor =
        armed(
            (point, outcome) -> {
              events.add("onOutcome");
              throw new IllegalStateException("fixture: the adoption failed");
            });
    monitor.seedSnapshotOutcome(
        2, new RatifyLoop.Outcome(pparams(), GovRelation.ROOT, List.of(), List.of()));

    monitor.applyBlock(point(2, 10), new byte[0]);

    assertEquals(1, monitor.skippedEnactments(), "fixture: the boundary threw");
    assertEquals(List.of("onOutcome", "prune", "entered:2"), events);
  }

  /** (+) A block that is not a new boundary publishes nothing. */
  @Test
  void aBlockInTheSameEpochPublishesNothing() {
    RatifyMonitor monitor = armed((point, outcome) -> events.add("onOutcome"));
    monitor.applyBlock(point(5, 10), new byte[0]);
    events.clear();

    monitor.applyBlock(point(5, 20), new byte[0]);

    assertEquals(List.of(), events);
  }

  /** (-) A rollback below the boundary publishes the lower epoch, so the view is pending again. */
  @Test
  void aRollbackBelowTheBoundaryPublishesTheLowerEpoch() {
    RatifyMonitor monitor = armed((point, outcome) -> events.add("onOutcome"));
    monitor.applyBlock(point(5, 10), new byte[0]);
    events.clear();

    monitor.rollbackTo(point(4, 50));

    assertEquals(List.of("entered:4"), events);
  }

  /** (+) A rollback inside the entered epoch publishes nothing. */
  @Test
  void aRollbackInsideTheEnteredEpochPublishesNothing() {
    RatifyMonitor monitor = armed((point, outcome) -> events.add("onOutcome"));
    monitor.applyBlock(point(5, 10), new byte[0]);
    events.clear();

    monitor.rollbackTo(point(5, 5));

    assertEquals(List.of(), events);
  }

  /** (+) A TRUST resume's installed sidecar publishes the sidecar's epoch. */
  @Test
  void anInstalledSidecarPublishesItsEpoch() {
    long e = 5L;
    Point settled = Point.at(EPOCHS.firstSlotOf(e) + 10, filled(32, 1));
    RatifyMonitor writer = armed((point, outcome) -> {});
    writer.seedEmptyEraEntryPulser(e, new byte[0], GovRelation.ROOT);
    byte[] payload = writer.exportPulserSidecar(settled).orElseThrow();
    events.clear();

    RatifyMonitor resumed = armed((point, outcome) -> {});
    assertTrue(resumed.installPulserSidecar(settled, payload));

    assertEquals(List.of("entered:5"), events);
  }

  /** (+) Without a sink (null restores the no-op default) nothing throws. */
  @Test
  void aNullSinkIsTheNoOpDefault() {
    RatifyMonitor monitor = armed((point, outcome) -> {});
    monitor.setEnteredEpochSink(null);

    monitor.applyBlock(point(5, 10), new byte[0]);

    assertEquals(List.of("prune"), events);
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

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
