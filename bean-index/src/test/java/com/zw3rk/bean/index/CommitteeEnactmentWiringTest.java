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
package com.zw3rk.bean.index;

import static com.zw3rk.bean.index.CommitteeEnactmentScenario.COLD_ADD;
import static com.zw3rk.bean.index.CommitteeEnactmentScenario.COLD_KEEP;
import static com.zw3rk.bean.index.CommitteeEnactmentScenario.COLD_REMOVE;
import static com.zw3rk.bean.index.CommitteeEnactmentScenario.block;
import static com.zw3rk.bean.index.CommitteeEnactmentScenario.f32;
import static com.zw3rk.bean.index.CommitteeEnactmentScenario.projection;
import static com.zw3rk.bean.index.CommitteeEnactmentScenario.seededTracker;
import static com.zw3rk.bean.index.CommitteeEnactmentScenario.tabled;
import static com.zw3rk.bean.index.CommitteeEnactmentScenario.updateCommittee;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.http.scan.ScanGovApi;
import com.zw3rk.bean.index.ingest.ChainEvent;
import com.zw3rk.bean.index.ingest.ChainEventBus;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.HexFormat;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Task&nbsp;#80 (COV-R4) — end-to-end committee enactment through the production wiring shape: an
 * accounting projection (subscribed FIRST, exactly as {@code
 * BeanIndexMain.assembleRuntimeProjections} subscribes {@code wireAccountingProjection} before
 * {@code wireCommitteeTracker}) computes the boundary RATIFY/ENACT and stashes the enacted
 * committee actions in a {@link CommitteeEnactmentBridge}; a {@link CommitteeStateTracker}
 * (subscribed SECOND) takes them for the same block and folds them through {@code apply(block,
 * enacted)}. Proves the served committee reflects the enacted membership change under enforce,
 * stays byte-exact under monitor, and that the enacted set reaches the SAME block (subscriber
 * ordering) exactly once.
 */
final class CommitteeEnactmentWiringTest {

  private static final HexFormat HEX = HexFormat.of();

  /**
   * Wire the two subscribers onto {@code bus} in the production order: accounting first (its sink
   * feeds the bridge), committee tracker second (it takes the bridge's stash for each block).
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
              /* below the seed — not exercised here */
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

  // ------------------------------------------------------------------ positive (enforce)

  @Test
  void enforceEnactsTheUpdateCommitteeIntoTheServedCommittee() {
    ChainEventBus bus = new ChainEventBus();
    GovState gov = tabled(f32(0x03), updateCommittee());
    LedgerAccountingProjection accounting = projection(gov, true); // enforce
    CommitteeStateTracker committee = seededTracker();
    CommitteeEnactmentBridge bridge = new CommitteeEnactmentBridge();
    wire(bus, accounting, committee, bridge);

    bus.publish(new ChainEvent.RollForward(block(30_000, 0xA1, 1))); // epoch 300, no boundary
    // Nothing enacted yet: the seed committee still stands.
    assertEquals(2, committee.memberCount());
    assertTrue(committee.member(COLD_REMOVE).isPresent());

    IngestBlock boundary = block(30_100, 0xB1, 2); // crosses into epoch 301 → enacts
    bus.publish(new ChainEvent.RollForward(boundary));

    // The enacted UpdateCommittee removed COLD_REMOVE, added COLD_ADD (term 800), set quorum 3/5.
    assertTrue(committee.hasCommittee());
    assertEquals(2, committee.memberCount());
    assertTrue(committee.member(COLD_REMOVE).isEmpty(), "removed member is gone");
    assertTrue(committee.member(COLD_KEEP).isPresent(), "untouched member remains");
    assertEquals(800L, committee.member(COLD_ADD).orElseThrow().termEpoch(), "added member");
    assertEquals(Ratio.of(3, 5), committee.threshold(), "quorum enacted");

    // The /governance/committee surface serves the new membership.
    LedgerProjection ledger = new LedgerProjection();
    ScanGovApi api =
        new ScanGovApi(
            ledger,
            Fixtures.legacyGovernanceQueries(ledger, null, null, committee, () -> 400L, null));
    String json = api.committeeState();
    assertTrue(json.contains("\"memberCount\":2"), json);
    assertTrue(json.contains(HEX.formatHex(COLD_ADD.hash())), json);
    assertFalse(json.contains(HEX.formatHex(COLD_REMOVE.hash())), json);
  }

  @Test
  void enforceEnactsNoConfidenceDissolvingTheServedCommittee() {
    ChainEventBus bus = new ChainEventBus();
    GovState gov = tabled(f32(0x03), new GovAction.NoConfidence(Optional.empty()));
    LedgerAccountingProjection accounting = projection(gov, true); // enforce
    CommitteeStateTracker committee = seededTracker();
    CommitteeEnactmentBridge bridge = new CommitteeEnactmentBridge();
    wire(bus, accounting, committee, bridge);

    bus.publish(new ChainEvent.RollForward(block(30_000, 0xA1, 1)));
    bus.publish(
        new ChainEvent.RollForward(block(30_100, 0xB1, 2))); // cross the boundary → dissolve

    assertFalse(committee.hasCommittee(), "no-confidence dissolved the committee");
    assertEquals(0, committee.memberCount());
  }

  // ------------------------------------------------------------------ negative (monitor)

  @Test
  void monitorLeavesTheServedCommitteeByteExact() {
    ChainEventBus bus = new ChainEventBus();
    GovState gov = tabled(f32(0x03), updateCommittee());
    LedgerAccountingProjection accounting = projection(gov, false); // monitor
    CommitteeStateTracker committee = seededTracker();
    CommitteeEnactmentBridge bridge = new CommitteeEnactmentBridge();
    wire(bus, accounting, committee, bridge);

    bus.publish(new ChainEvent.RollForward(block(30_000, 0xA1, 1)));
    bus.publish(new ChainEvent.RollForward(block(30_100, 0xB1, 2))); // cross the boundary (monitor)

    // Monitor leaves the served committee at the seed: COLD_REMOVE still present, quorum 2/3.
    assertTrue(committee.member(COLD_REMOVE).isPresent(), "monitor did not remove the member");
    assertTrue(committee.member(COLD_ADD).isEmpty(), "monitor did not add the member");
    assertEquals(2, committee.memberCount());
    assertEquals(Ratio.of(2, 3), committee.threshold(), "quorum unchanged under monitor");
  }

  // ------------------------------------------------------------------ subscriber ordering

  @Test
  void theEnactedSetReachesTheSameBlockExactlyOnce() {
    ChainEventBus bus = new ChainEventBus();
    GovState gov = tabled(f32(0x03), updateCommittee());
    LedgerAccountingProjection accounting = projection(gov, true); // enforce
    CommitteeStateTracker committee = seededTracker();
    CommitteeEnactmentBridge bridge = new CommitteeEnactmentBridge();
    wire(bus, accounting, committee, bridge);

    bus.publish(new ChainEvent.RollForward(block(30_000, 0xA1, 1)));
    IngestBlock boundary = block(30_100, 0xB1, 2);
    bus.publish(new ChainEvent.RollForward(boundary));

    // The committee tracker folded the enacted set at the SAME block (its tip is the boundary
    // block), the bridge is drained (take consumed it — not lost, not left to double-apply), and
    // the
    // membership change happened exactly once (COLD_ADD present, COLD_REMOVE gone — not re-added).
    assertEquals(boundary.point(), committee.tip().orElseThrow());
    assertTrue(bridge.isEmpty(), "the bridge stash was consumed by the committee subscriber");
    assertEquals(2, committee.memberCount());
    assertTrue(committee.member(COLD_ADD).isPresent());
    assertTrue(committee.member(COLD_REMOVE).isEmpty());
  }
}
