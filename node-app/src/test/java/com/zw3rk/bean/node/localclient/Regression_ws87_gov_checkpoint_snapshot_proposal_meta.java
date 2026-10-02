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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.ChainReader.ServedHeader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * WS87(a) — the governance-checkpoint gap from {@code reports/WS82.md} (d): {@code GetProposals}
 * could not serve a snapshot-tabled proposal's procedure after a TRUST resume that does not re-read
 * the snapshot's raw bytes ({@code snapshotStateBytes == null}), because {@link GovState#seeded}
 * attaches no {@link GovState.ProposalMeta} to a snapshot-tabled proposal and the checkpoint
 * ({@code GovStateCheckpointCodec}) only ever persisted meta for a followed-block-tabled one.
 *
 * <p>Fix (additive, no wire-format version bump needed — see {@code
 * GovState#withProposalMeta}/{@code postSnapshotProposalIds}' widened javadoc): at boot, attach
 * each snapshot-tabled proposal's own byte-exact meta via {@link GovState#withProposalMeta}
 * (sourced from {@link SnapshotGovStateLoader#decodeProposalMeta}); the EXISTING {@code
 * GovStateCheckpointCodec} then persists it like any other tabled proposal's meta, since {@link
 * GovState#postSnapshotProposalIds()} already generalises to "every meta-carrying tabled id", not
 * only followed-block ones. {@link SnapshotNodeQueryState#proposalsCbor}'s {@code build} already
 * tries {@code gov.proposalMeta(id)} first (falling back to the snapshot's in-memory bytes only
 * when that is empty), so once the checkpoint carries the meta, {@code GetProposals} needs no
 * snapshot bytes at all after a TRUST resume.
 */
final class Regression_ws87_gov_checkpoint_snapshot_proposal_meta {

  private static byte[] h28(int b) {
    byte[] out = new byte[28];
    java.util.Arrays.fill(out, (byte) b);
    return out;
  }

  /** A stock-shaped {@code ProposalProcedure} (deposit, reward account, InfoAction, anchor). */
  private static byte[] stockProcedure(long deposit) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeUInt(deposit)
        .writeBytes(new byte[29])
        .writeArrayHeader(1)
        .writeUInt(6) // InfoAction
        .writeArrayHeader(2)
        .writeText("https://")
        .writeBytes(new byte[32]) // anchor
        .toByteArray();
  }

  /** A verbatim 7-field {@code GovActionState} as a snapshot's proposals omap holds it. */
  private static byte[] snapshotGovActionState(
      GovActionId id, byte[] procedure, long proposedIn, long expiresAfter) {
    return new CborWriter()
        .writeArrayHeader(7)
        .writeArrayHeader(2)
        .writeBytes(id.txId())
        .writeUInt(id.index())
        .writeMapHeader(0) // gasCommitteeVotes
        .writeMapHeader(0) // gasDRepVotes
        .writeMapHeader(0) // gasStakePoolVotes
        .writeEncoded(procedure)
        .writeUInt(proposedIn)
        .writeUInt(expiresAfter)
        .toByteArray();
  }

  /**
   * A minimal {@code ConwayGovState} ({@code [proposals, idx1..idx6]}) whose {@code proposals =
   * [roots, omap]} holds exactly {@code gas} — the same hermetic shape {@code
   * GovStateProbeTest#loadProposalGovActionStatesRawCapturesVerbatimInOrder} uses (the proposals
   * loader never reads past the omap, so idx 1..6 are present only for shape).
   */
  private static byte[] rawConwayGovState(byte[] gas) {
    CborWriter w = new CborWriter().writeArrayHeader(7); // ConwayGovState
    w.writeArrayHeader(2); // proposals = [roots, omap]
    w.writeArrayHeader(4); // roots = 4x StrictMaybe GovActionId
    for (int i = 0; i < 4; i++) {
      w.writeArrayHeader(0); // SNothing
    }
    w.writeArrayHeader(1); // omap = [gas]
    w.writeEncoded(gas);
    for (int i = 1; i < 7; i++) {
      w.writeArrayHeader(0); // idx 1..6, never read here
    }
    return w.toByteArray();
  }

  @Test
  void decodeProposalMetaExtractsTheByteExactTuple() {
    GovActionId id = new GovActionId(h28(0xaa), 0);
    byte[] procedure = stockProcedure(1_000_000L);
    byte[] gas = snapshotGovActionState(id, procedure, 100, 130);
    byte[] rawGov = rawConwayGovState(gas);

    Map<GovActionId, GovState.ProposalMeta> meta =
        SnapshotGovStateLoader.decodeProposalMeta(rawGov);
    assertEquals(1, meta.size());
    GovState.ProposalMeta m = meta.get(id);
    assertEquals(100, m.proposedIn());
    assertEquals(130, m.expiresAfter());
    assertArrayEquals(procedure, m.rawProcedure());
  }

  @Test
  void withProposalMetaSurvivesACheckpointRoundTrip() {
    GovActionId id = new GovActionId(h28(0xaa), 0);
    byte[] procedure = stockProcedure(1_000_000L);
    ProposalProcedure typed =
        new ProposalProcedure(1_000_000L, new byte[29], new GovAction.InfoAction());
    GovState seeded = GovState.seeded(Map.of(id, typed), Map.of());

    // BEFORE the fix: a plain seeded GovState carries no meta, and the checkpoint cannot record
    // what was never attached — the known, documented gap for a checkpoint written by old code.
    byte[] cpWithoutFix = GovStateCheckpointCodec.encode(seeded, VoteDelegationState.EMPTY);
    GovStateCheckpointCodec.GovStateCheckpoint decodedWithoutFix =
        GovStateCheckpointCodec.decode(cpWithoutFix);
    assertTrue(
        decodedWithoutFix.gov().proposalMeta(id).isEmpty(),
        "characterizes the pre-WS87 gap: a snapshot-tabled proposal round-trips with no meta");

    // WS87: the boot-time fix attaches the snapshot's own meta before the checkpoint is written.
    GovState withMeta =
        seeded.withProposalMeta(Map.of(id, new GovState.ProposalMeta(100, 130, procedure)));
    byte[] cp = GovStateCheckpointCodec.encode(withMeta, VoteDelegationState.EMPTY);
    GovStateCheckpointCodec.GovStateCheckpoint decoded = GovStateCheckpointCodec.decode(cp);

    Optional<GovState.ProposalMeta> restored = decoded.gov().proposalMeta(id);
    assertTrue(restored.isPresent(), "the snapshot-tabled proposal's meta survives the checkpoint");
    assertEquals(100, restored.get().proposedIn());
    assertEquals(130, restored.get().expiresAfter());
    assertArrayEquals(procedure, restored.get().rawProcedure());
    assertEquals(
        List.of(id),
        decoded.gov().postSnapshotProposalIds(),
        "the widened postSnapshotProposalIds now reports the snapshot-origin id too");
  }

  private static ChainReader stubReader() {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(Point.ORIGIN, 0);
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return Optional.empty();
      }

      @Override
      public Optional<ServedHeader> nextHeader(Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return Optional.empty();
      }
    };
  }

  @Test
  void aTrustResumeWithoutSnapshotBytesStillServesTheSnapshotProposalByteExact() {
    // End-to-end: the proposal is tabled ONLY by the snapshot (never a followed block). Model a
    // TRUST resume: decode a checkpoint written with the WS87 fix, then serve GetProposals from
    // ONLY the restored GovState — no snapshotProposalsRaw / snapshotPulserRaw bound at all (the
    // exact condition a TRUST resume without snapshotStateBytes is in).
    GovActionId id = new GovActionId(h28(0xaa), 0);
    byte[] procedure = stockProcedure(2_000_000L);
    ProposalProcedure typed =
        new ProposalProcedure(2_000_000L, new byte[29], new GovAction.InfoAction());
    GovState withMeta =
        GovState.seeded(Map.of(id, typed), Map.of())
            .withProposalMeta(Map.of(id, new GovState.ProposalMeta(200, 260, procedure)));
    byte[] cp = GovStateCheckpointCodec.encode(withMeta, VoteDelegationState.EMPTY);
    GovState resumedGov = GovStateCheckpointCodec.decode(cp).gov();

    SnapshotNodeQueryState s = new SnapshotNodeQueryState(null, null, stubReader());
    // No bindProposals/bindSnapshotPulser at all: snapshotProposalsRaw and snapshotPulserRaw stay
    // null, exactly as a TRUST resume without snapshotStateBytes leaves them (GovernanceBoot.java,
    // the `if (snapshotStateBytes != null)` guard around that wiring). Only the RATIFY monitor's
    // pulser freeze — restored from the SAME checkpoint on every real TRUST resume — is bound.
    s.bindPulserProposals(epoch -> Optional.of(resumedGov), slot -> 1L);

    byte[] cbor = s.proposalsCbor(new CborWriter().writeArrayHeader(0).toByteArray());

    byte[] expectedGas =
        StakingQueryCodec.encodeGovActionState(
            new StakingQueryCodec.GovActionStateView(
                id, Map.of(), Map.of(), Map.of(), procedure, 200, 260));
    byte[] expected = StakingQueryCodec.encodeProposals(List.of(expectedGas));
    assertArrayEquals(
        expected,
        cbor,
        "GetProposals serves the snapshot-tabled proposal's procedure byte-exact after a TRUST"
            + " resume with no snapshot bytes available");
  }
}
