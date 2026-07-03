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

import static com.zw3rk.bean.index.CommitteeEnactmentScenario.block;
import static com.zw3rk.bean.index.CommitteeEnactmentScenario.f32;
import static com.zw3rk.bean.index.CommitteeEnactmentScenario.projection;
import static com.zw3rk.bean.index.CommitteeEnactmentScenario.tabled;
import static com.zw3rk.bean.index.CommitteeEnactmentScenario.updateCommittee;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.Test;

/**
 * Task&nbsp;#80 (COV-R4) — the ledger-accounting projection's enacted-committee-action <b>sink</b>
 * ({@link LedgerAccountingProjection#withEnactedActionSink}). At each epoch boundary the projection
 * runs Conway RATIFY/ENACT (#71/#75); this proves that when the boundary enacts an {@code
 * update_committee} / {@code no_confidence} it resolves the action (via the enactment source's
 * {@code GovState}) and hands it to the sink — tagged with the boundary block — under
 * <b>enforce</b> only, filtered to the two committee-affecting arms. Under monitor the sink is
 * handed an empty list so the served committee stays byte-exact (the #75 baseline).
 *
 * <p>Synthetic ground truth (no oracle, no network): {@link CommitteeEnactmentScenario} tables a
 * committee action with a unanimous DRep+SPO {@code YES} over a PV10 pparams array whose voting
 * thresholds are all ½, so the action ratifies by construction.
 */
final class LedgerAccountingProjectionCommitteeEnactmentTest {

  /** The update-map CBOR for a ParameterChange that sets {@code minFeeA} (key 0). */
  private static byte[] minFeeAUpdate(long value) {
    return new CborWriter().writeMapHeader(1).writeUInt(0).writeUInt(value).toByteArray();
  }

  /** A capturing sink recording every (boundaryBlock, enactedActions) the projection delivers. */
  private static final class CapturingSink implements BiConsumer<IndexPoint, List<GovAction>> {
    final List<IndexPoint> points = new ArrayList<>();
    final List<List<GovAction>> actions = new ArrayList<>();

    @Override
    public void accept(IndexPoint point, List<GovAction> enacted) {
      points.add(point);
      actions.add(enacted);
    }
  }

  private static LedgerAccountingProjection withSink(
      GovState gov, boolean enforce, CapturingSink sink) {
    return projection(gov, enforce).withEnactedActionSink(sink);
  }

  // ------------------------------------------------------------------ positive (enforce)

  @Test
  void enforceDeliversTheEnactedUpdateCommitteeToTheSinkForTheBoundaryBlock() {
    GovState gov = tabled(f32(0x03), updateCommittee());
    CapturingSink sink = new CapturingSink();
    LedgerAccountingProjection p = withSink(gov, true, sink);

    // Sanity: the candidate outcome for the boundary actually enacts the UpdateCommittee.
    assertEquals(
        1,
        p.candidateEnactmentForEpoch(301).orElseThrow().enactedIds().size(),
        "the tabled UpdateCommittee ratifies at the boundary");

    p.apply(block(30_000, 0xA1, 1)); // within epoch 300 — no boundary, no sink call
    assertTrue(sink.points.isEmpty(), "no boundary crossed yet: the sink is not invoked");

    IngestBlock boundary = block(30_100, 0xB1, 2); // crosses into epoch 301
    p.apply(boundary);

    assertEquals(1, sink.points.size(), "the sink fires once for the boundary block");
    assertEquals(boundary.point(), sink.points.get(0), "tagged with the boundary block's point");
    List<GovAction> enacted = sink.actions.get(0);
    assertEquals(1, enacted.size(), "the enacted committee action is delivered");
    assertInstanceOf(GovAction.UpdateCommittee.class, enacted.get(0));
  }

  @Test
  void enforceDeliversTheEnactedNoConfidenceToTheSink() {
    GovState gov = tabled(f32(0x03), new GovAction.NoConfidence(Optional.empty()));
    CapturingSink sink = new CapturingSink();
    LedgerAccountingProjection p = withSink(gov, true, sink);

    p.apply(block(30_000, 0xA1, 1));
    p.apply(block(30_100, 0xB1, 2)); // cross the boundary

    assertEquals(1, sink.actions.size());
    List<GovAction> enacted = sink.actions.get(0);
    assertEquals(1, enacted.size());
    assertInstanceOf(GovAction.NoConfidence.class, enacted.get(0));
  }

  // ------------------------------------------------------------------ negative

  @Test
  void monitorDeliversAnEmptyListSoTheServedCommitteeIsUnchanged() {
    GovState gov = tabled(f32(0x03), updateCommittee());
    CapturingSink sink = new CapturingSink();
    LedgerAccountingProjection p = withSink(gov, false, sink); // monitor

    p.apply(block(30_000, 0xA1, 1));
    p.apply(block(30_100, 0xB1, 2)); // cross the boundary in monitor mode

    assertEquals(1, sink.actions.size(), "the sink still fires at the boundary");
    assertTrue(sink.actions.get(0).isEmpty(), "monitor delivers NO enacted committee actions");
  }

  @Test
  void aNonCommitteeEnactedActionIsFilteredOutOfTheSink() {
    // A ParameterChange enacts under enforce (it changes minFeeA), but it is NOT a committee
    // action,
    // so the committee sink receives an empty list (the pparams path handles it, #75).
    GovAction pc =
        new GovAction.ParameterChange(Optional.empty(), minFeeAUpdate(99L), Optional.empty());
    GovState gov = tabled(f32(0x03), pc);
    CapturingSink sink = new CapturingSink();
    LedgerAccountingProjection p = withSink(gov, true, sink);

    p.apply(block(30_000, 0xA1, 1));
    p.apply(block(30_100, 0xB1, 2)); // cross the boundary

    assertEquals(
        99L,
        p.protocolParams().orElseThrow().minFeeA(),
        "the ParameterChange still enacts into the served pparams (#75)");
    assertEquals(1, sink.actions.size());
    assertTrue(
        sink.actions.get(0).isEmpty(), "a non-committee enacted action is not fed to the sink");
  }
}
