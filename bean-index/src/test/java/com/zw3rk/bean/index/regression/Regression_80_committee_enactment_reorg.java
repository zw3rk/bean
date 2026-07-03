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
package com.zw3rk.bean.index.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.CommitteeEnactmentBridge;
import com.zw3rk.bean.index.CommitteeEnactmentScenario;
import com.zw3rk.bean.index.CommitteeStateTracker;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LedgerAccountingProjection;
import com.zw3rk.bean.index.ingest.ChainEvent;
import com.zw3rk.bean.index.ingest.ChainEventBus;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Ratio;
import org.junit.jupiter.api.Test;

/**
 * Regression for task&nbsp;#80 (COV-R4): a reorg across the enacting epoch boundary must revert the
 * enacted committee membership change. The enacted {@code update_committee} flows into the {@link
 * CommitteeStateTracker} through {@code apply(block, enactedActions)} (via the {@link
 * CommitteeEnactmentBridge}, NOT a side channel), so the tracker's {@code snapshotForUndo}
 * inverse-op journal reverts it when the boundary-crossing block is rolled back.
 *
 * <p>Before the fix the committee tracker's only production caller fed it an empty enacted list
 * (enactment "gated on the ratify wiring"), so no membership change was ever applied — and thus
 * none could be reverted. This drives the real wiring shape (accounting projection subscribed
 * first, committee tracker second) and asserts the reorg restores the seed committee.
 */
final class Regression_80_committee_enactment_reorg {

  /**
   * Wire the two subscribers in the production order: accounting first, committee tracker second.
   */
  private static void wire(
      ChainEventBus bus,
      LedgerAccountingProjection accounting,
      CommitteeStateTracker committee,
      CommitteeEnactmentBridge bridge) {
    accounting.withEnactedActionSink(bridge);
    bus.subscribe(
        event -> {
          switch (event) {
            case ChainEvent.RollForward f -> accounting.apply(f.block());
            case ChainEvent.RollBackward b -> accounting.rollbackTo(b.target());
            case ChainEvent.RollBackwardToOrigin ignored -> {
              /* not exercised */
            }
          }
        });
    bus.subscribe(
        event -> {
          switch (event) {
            case ChainEvent.RollForward f ->
                committee.apply(f.block(), bridge.take(f.block().point()));
            case ChainEvent.RollBackward b -> committee.rollbackTo(b.target());
            case ChainEvent.RollBackwardToOrigin ignored -> committee.rollbackToOrigin();
          }
        });
  }

  @Test
  void reorgAcrossTheEnactingBoundaryRevertsTheCommittee() {
    ChainEventBus bus = new ChainEventBus();
    GovState gov =
        CommitteeEnactmentScenario.tabled(
            CommitteeEnactmentScenario.f32(0x03), CommitteeEnactmentScenario.updateCommittee());
    LedgerAccountingProjection accounting = CommitteeEnactmentScenario.projection(gov, true);
    CommitteeStateTracker committee = CommitteeEnactmentScenario.seededTracker();
    CommitteeEnactmentBridge bridge = new CommitteeEnactmentBridge();
    wire(bus, accounting, committee, bridge);

    IngestBlock preBoundary = CommitteeEnactmentScenario.block(30_000, 0xA1, 1); // epoch 300
    bus.publish(new ChainEvent.RollForward(preBoundary));
    bus.publish(
        new ChainEvent.RollForward(
            CommitteeEnactmentScenario.block(30_100, 0xB1, 2))); // boundary → enacts

    // The enactment landed: COLD_REMOVE gone, COLD_ADD present, quorum 3/5.
    assertTrue(committee.member(CommitteeEnactmentScenario.COLD_REMOVE).isEmpty());
    assertTrue(committee.member(CommitteeEnactmentScenario.COLD_ADD).isPresent());
    assertEquals(Ratio.of(3, 5), committee.threshold());

    // Reorg the boundary-crossing block off: the enacted committee change reverts with it.
    bus.publish(new ChainEvent.RollBackward(preBoundary.point()));

    assertTrue(
        committee.member(CommitteeEnactmentScenario.COLD_REMOVE).isPresent(),
        "the removed member is restored by the reorg");
    assertTrue(
        committee.member(CommitteeEnactmentScenario.COLD_ADD).isEmpty(),
        "the added member is rolled off by the reorg");
    assertEquals(Ratio.of(2, 3), committee.threshold(), "the seed quorum is restored");
    assertEquals(2, committee.memberCount());
    assertEquals(preBoundary.point(), committee.tip().orElseThrow());
  }
}
