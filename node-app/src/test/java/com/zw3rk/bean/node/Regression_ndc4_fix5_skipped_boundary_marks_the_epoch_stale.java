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
 * NDC fix5 (L2/R4): the RATIFY monitor tells its {@link RatifyMonitor.BoundarySink} when it entered
 * an epoch WITHOUT tallying it (a missing prior pulser, or a tally that threw), and the committee
 * seam keeps the first such epoch ({@code LiveCommittee.staleFromEpoch}). A skipped boundary did
 * not apply that boundary's enactments: the committee, the proposal set and the roots may differ
 * from the chain's from that epoch on. The skip is announced BEFORE the epoch is published as
 * entered, so no reader sees the epoch entered without seeing it stale. A tallied boundary (or a
 * sidecar) at or after the stale epoch repairs it; a rollback below it clears it, a rollback inside
 * it does not (the re-crossing is of a later boundary).
 */
final class Regression_ndc4_fix5_skipped_boundary_marks_the_epoch_stale {

  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);
  private static final long BOOTSTRAP_EPOCH = 1L; // firstEpoch = 2

  /** Everything the monitor's hooks and the sinks saw, in order. */
  private final List<String> events = new ArrayList<>();

  private final FullNodeMain.LiveCommittee committee =
      new FullNodeMain.LiveCommittee(Map.of(), Ratio.of(1, 2), true)
          .enteredEpochSeed(BOOTSTRAP_EPOCH);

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
    monitor.setEnteredEpochSink(
        epoch -> {
          events.add("entered:" + epoch);
          committee.enteredEpoch(epoch);
        });
    monitor.setBoundarySink(
        new RatifyMonitor.BoundarySink() {
          @Override
          public void skipped(long epoch) {
            events.add("skipped:" + epoch);
            committee.skipped(epoch);
          }

          @Override
          public void tallied(long epoch) {
            events.add("tallied:" + epoch);
            committee.tallied(epoch);
          }

          @Override
          public void rolledBack(long epoch) {
            events.add("rolledBack:" + epoch);
            committee.rolledBack(epoch);
          }
        });
    return monitor;
  }

  /** (-) A missing prior pulser: skipped, announced before the epoch is published. */
  @Test
  void aMissingPulserBoundaryIsAnnouncedSkippedBeforeItIsEntered() {
    RatifyMonitor monitor = armed((point, outcome) -> events.add("onOutcome"));

    monitor.applyBlock(point(5, 10), new byte[0]);

    assertEquals(1, monitor.missingPulserEpochs(), "fixture: the missing-pulser branch");
    assertEquals(List.of("prune", "skipped:5", "entered:5"), events);
    assertEquals(5L, committee.staleFromEpoch());
  }

  /** (-) A tally that threw: the same. */
  @Test
  void aBoundaryThatThrewIsAnnouncedSkippedBeforeItIsEntered() {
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
    assertEquals(List.of("onOutcome", "prune", "skipped:2", "entered:2"), events);
    assertEquals(2L, committee.staleFromEpoch());
  }

  /** (+) A tallying boundary announces no skip and leaves nothing stale. */
  @Test
  void aTalliedBoundaryIsNotSkipped() {
    RatifyMonitor monitor = armed((point, outcome) -> events.add("onOutcome"));
    monitor.seedSnapshotOutcome(
        2, new RatifyLoop.Outcome(pparams(), GovRelation.ROOT, List.of(), List.of()));

    monitor.applyBlock(point(2, 10), new byte[0]);

    assertEquals(List.of("onOutcome", "tallied:2", "entered:2"), events);
    assertEquals(Long.MAX_VALUE, committee.staleFromEpoch());
  }

  /** (+) A later tallied boundary repairs the stale mark. */
  @Test
  void aLaterTalliedBoundaryRepairsIt() {
    RatifyMonitor monitor = armed((point, outcome) -> events.add("onOutcome"));
    monitor.applyBlock(point(5, 10), new byte[0]); // missing pulser: stale from 5
    assertEquals(5L, committee.staleFromEpoch());
    committee.tallied(4); // an earlier epoch's tally says nothing about the skipped one
    assertEquals(5L, committee.staleFromEpoch());

    committee.tallied(6);

    assertEquals(Long.MAX_VALUE, committee.staleFromEpoch());
  }

  /** (+) A TRUST resume's installed sidecar (the exact committee) repairs it. */
  @Test
  void anInstalledSidecarRepairsIt() {
    long e = 6L;
    Point settled = Point.at(EPOCHS.firstSlotOf(e) + 10, filled(32, 1));
    RatifyMonitor writer = armed((point, outcome) -> {});
    writer.seedEmptyEraEntryPulser(e, new byte[0], GovRelation.ROOT);
    byte[] payload = writer.exportPulserSidecar(settled).orElseThrow();

    RatifyMonitor resumed = armed((point, outcome) -> {});
    resumed.applyBlock(point(5, 10), new byte[0]); // skipped: stale from 5
    assertEquals(5L, committee.staleFromEpoch());
    events.clear();
    assertTrue(resumed.installPulserSidecar(settled, payload));

    assertEquals(List.of("tallied:6", "entered:6"), events);
    assertEquals(Long.MAX_VALUE, committee.staleFromEpoch());
  }

  /**
   * (+) Putting back the exact committee a sidecar carries ({@code LiveCommittee.restore}) repairs
   * a skipped one, whether or not the monitor goes on to publish a later epoch.
   */
  @Test
  void restoringTheCommitteeFromASidecarRepairsIt() {
    committee.skipped(5);
    assertEquals(5L, committee.staleFromEpoch());

    committee.restore(committee.membership());

    assertEquals(Long.MAX_VALUE, committee.staleFromEpoch());
  }

  /** (+) A rollback below the stale epoch clears it: the re-crossing re-decides. */
  @Test
  void aRollbackBelowTheStaleEpochClearsIt() {
    RatifyMonitor monitor = armed((point, outcome) -> events.add("onOutcome"));
    monitor.applyBlock(point(5, 10), new byte[0]);
    events.clear();

    monitor.rollbackTo(point(4, 50));

    assertEquals(List.of("rolledBack:4", "entered:4"), events);
    assertEquals(Long.MAX_VALUE, committee.staleFromEpoch());
  }

  /**
   * (-) A rollback INSIDE the stale epoch does not: epochs 5 and 6 were both skipped, and a
   * rollback into epoch 5 (after its crossing block) lowers the entered epoch but epoch 5 stays
   * skipped. Clearing it there would answer a KNOWN view for a point whose boundary was never
   * applied.
   */
  @Test
  void aRollbackInsideTheStaleEpochKeepsIt() {
    RatifyMonitor monitor = armed((point, outcome) -> events.add("onOutcome"));
    monitor.applyBlock(point(5, 10), new byte[0]);
    monitor.applyBlock(point(6, 10), new byte[0]);
    assertEquals(5L, committee.staleFromEpoch(), "fixture: both boundaries skipped");
    events.clear();

    monitor.rollbackTo(point(5, 50));

    assertEquals(List.of("rolledBack:5", "entered:5"), events);
    assertEquals(5L, committee.staleFromEpoch());
  }

  /** (+) Without a sink (the default) nothing throws and nothing is announced. */
  @Test
  void withoutASinkNothingIsAnnounced() {
    RatifyMonitor monitor = armed((point, outcome) -> events.add("onOutcome"));
    monitor.setBoundarySink(null);

    monitor.applyBlock(point(5, 10), new byte[0]);

    assertEquals(List.of("prune", "entered:5"), events);
    assertEquals(Long.MAX_VALUE, committee.staleFromEpoch());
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
