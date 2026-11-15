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
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * WS87 — the governance-checkpoint gap from {@code reports/WS82.md} (d): {@code GetProposals} could
 * not serve a snapshot-tabled proposal's procedure after a TRUST resume that does not re-read the
 * snapshot's raw bytes ({@code snapshotStateBytes == null}).
 *
 * <p><b>Two distinct windows, two distinct fixes (supervisor review 2026-10-02).</b> {@code
 * SnapshotNodeQueryState#pulserView} has three sources, tried in order: (1) the snapshot's own DRep
 * pulser, served <em>only</em> while the tip is still in the snapshot's own epoch; (2) the RATIFY
 * monitor's pulser freeze, served after the first boundary; (3) the live {@link GovState} as a
 * fallback, each proposal looked up via {@code gov.proposalMeta(id)} (falling back to the
 * snapshot's raw bytes only when that is empty).
 *
 * <ul>
 *   <li><b>WS87(a)</b> ({@link GovState#withProposalMeta}, kept — see below) closes window (3):
 *       once a RATIFY boundary has passed, a snapshot-tabled proposal's {@link
 *       GovState.ProposalMeta} is attached at boot (from {@link
 *       SnapshotGovStateLoader#decodeProposalMeta}) and the checkpoint persists it like any other
 *       tabled proposal's meta ({@code GovStateCheckpointCodec#metaMapOf} iterates every tabled id,
 *       not only followed-block ones).
 *   <li><b>This fix (format 3, WS87 supervisor review)</b> closes window (1), which (a) could not:
 *       {@code GovState.proposalMeta}/{@code ProposalMeta} carries a procedure, not a verbatim,
 *       already-voted {@code GovActionState} — and critically, window (1) is reached only when
 *       <em>no</em> RATIFY boundary has yet occurred under this process, so neither the freeze (2)
 *       nor meta attached for the live-fallback (3) is even consulted; {@code pulserView}'s
 *       window-1 branch is the <em>only</em> correct source, and a TRUST resume without {@code
 *       snapshotStateBytes} previously had nothing to feed it. {@link GovStateCheckpointCodec}
 *       format 3 persists the snapshot pulser's own epoch and verbatim {@code GovActionState} map
 *       in the checkpoint itself, so {@code SnapshotNodeQueryState#bindSnapshotPulser} can be
 *       rebound from the checkpoint on a TRUST resume ({@code GovernanceBoot}'s {@code sigmaResume}
 *       branch).
 * </ul>
 */
final class Regression_ws87_gov_checkpoint_snapshot_proposal_meta {

  private static byte[] h28(int b) {
    byte[] out = new byte[28];
    java.util.Arrays.fill(out, (byte) b);
    return out;
  }

  /** 32-byte transaction ids, as {@link GovActionId} requires (SEC-D-1). */
  private static byte[] h32(int b) {
    byte[] out = new byte[32];
    java.util.Arrays.fill(out, (byte) b);
    return out;
  }

  /** A stock-shaped {@code ProposalProcedure} (deposit, reward account, InfoAction, anchor). */
  private static byte[] stockProcedure(long deposit) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeUInt(deposit)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0))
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
    GovActionId id = new GovActionId(h32(0xaa), 0);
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
    GovActionId id = new GovActionId(h32(0xaa), 0);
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
  void aTrustResumeAfterARatifyBoundaryServesTheSnapshotProposalViaTheFreeze() {
    // Window (3)/(2): a RATIFY boundary HAS occurred (a freeze exists for the queried epoch, via
    // bindPulserProposals), so pulserView's build() looks the id up through gov.proposalMeta —
    // WS87(a)'s mechanism, kept for exactly this window. No snapshotProposalsRaw /
    // snapshotPulserRaw
    // bound at all (the exact condition a TRUST resume without snapshotStateBytes is in).
    GovActionId id = new GovActionId(h32(0xaa), 0);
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
    // null, exactly as a TRUST resume without snapshotStateBytes leaves them. Only the RATIFY
    // monitor's pulser freeze — restored from its own sidecar on every real TRUST resume — is
    // bound.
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
            + " resume with no snapshot bytes available, once a RATIFY freeze exists");
  }

  /**
   * Window (1) — the gap WS87(a) alone left open (supervisor review 2026-10-02): a TRUST resume
   * without {@code snapshotStateBytes} <em>while still in the snapshot's own epoch</em> (no RATIFY
   * boundary has ever been crossed under this process, so {@code bindPulserProposals}'s freeze
   * source has nothing for this epoch either). {@code pulserView}'s only correct source here is its
   * first branch ({@code epoch == snapshotEpoch && snapshotPulser != null}) — neither the freeze
   * nor the live-{@link GovState} fallback (which deliberately excludes any id whose {@code
   * proposedIn} is not before the tip's epoch) ever serves it. This is the end-to-end regression
   * the v3 format exists to make pass: it <b>fails on pre-format-3 {@code
   * GovStateCheckpointCodec}</b> (the two-arg {@link GovStateCheckpointCodec#encode(GovState,
   * VoteDelegationState)} persists no pulser at all) and passes once the checkpoint carries {@code
   * snapshotEpoch}/the pulser's raw map.
   */
  @Test
  void aTrustResumeStillInTheSnapshotEpochServesItOnlyWhenTheCheckpointCarriesThePulser() {
    GovActionId id = new GovActionId(h32(0xaa), 0);
    byte[] procedure = stockProcedure(3_000_000L);
    long snapshotEpoch = 300;
    byte[] gas = snapshotGovActionState(id, procedure, snapshotEpoch, snapshotEpoch + 60);
    Map<GovActionId, byte[]> pulserRaw = Map.of(id, gas);
    // GovState.seeded's real shape: a snapshot-tabled proposal, no meta attached (WS87(a)'s
    // withProposalMeta is a SEPARATE, complementary mechanism for window (3); omitting it here is
    // deliberate, to isolate this test to the window-(1) mechanism alone).
    GovState seeded =
        GovState.seeded(
            Map.of(id, new ProposalProcedure(3_000_000L, new byte[29], new GovAction.InfoAction())),
            Map.of());

    // The ORIGINAL bootstrap boot (real snapshotStateBytes available) writes the checkpoint WITH
    // the snapshot pulser — exactly as GovernanceBoot's fresh-boot path now also persists it.
    byte[] cpWithPulser =
        GovStateCheckpointCodec.encode(
            seeded, VoteDelegationState.EMPTY, OptionalLong.of(snapshotEpoch), pulserRaw);
    // Characterizes the pre-fix gap still present for a checkpoint that carries no pulser (e.g. one
    // written by the plain two-arg encode every other caller still uses, or by pre-v3 code).
    byte[] cpWithoutPulser = GovStateCheckpointCodec.encode(seeded, VoteDelegationState.EMPTY);

    byte[] expected = StakingQueryCodec.encodeProposals(List.of(gas));

    assertArrayEquals(
        expected,
        serveProposalsAfterATrustResume(cpWithPulser, snapshotEpoch),
        "GetProposals serves the snapshot-tabled proposal byte-exact after a TRUST resume with no"
            + " snapshot bytes, while still in the snapshot's own epoch, when the checkpoint"
            + " carries the pulser (format 3)");
    assertFalse(
        Arrays.equals(expected, serveProposalsAfterATrustResume(cpWithoutPulser, snapshotEpoch)),
        "characterizes the gap: a checkpoint with no persisted pulser cannot serve it in this"
            + " window — neither the freeze (none crossed yet) nor the live fallback (excludes"
            + " proposedIn >= the tip's own epoch) can stand in for it");
  }

  /**
   * A TRUST resume, modelled exactly as {@code GovernanceBoot}'s {@code sigmaResume} branch now
   * wires it: decode the checkpoint, bind the live {@link GovState} fallback from it (no
   * snapshotProposalsRaw — no snapshot bytes), no RATIFY freeze for {@code snapshotEpoch} (none has
   * ever been crossed under this process), and — only when the checkpoint carries one — the
   * snapshot's own pulser.
   */
  private static byte[] serveProposalsAfterATrustResume(byte[] checkpoint, long snapshotEpoch) {
    GovStateCheckpointCodec.GovStateCheckpoint decoded = GovStateCheckpointCodec.decode(checkpoint);
    SnapshotNodeQueryState s = new SnapshotNodeQueryState(null, null, stubReader());
    s.bindProposals(Map.of(), () -> decoded.gov().tabledProposals().keySet(), decoded::gov);
    s.bindPulserProposals(epoch -> Optional.empty(), slot -> snapshotEpoch);
    if (decoded.snapshotEpoch().isPresent() && !decoded.snapshotPulserRaw().isEmpty()) {
      s.bindSnapshotPulser(decoded.snapshotEpoch().getAsLong(), decoded.snapshotPulserRaw());
    }
    return s.proposalsCbor(new CborWriter().writeArrayHeader(0).toByteArray());
  }

  @Test
  void formatThreeRoundTripsTheSnapshotEpochAndPulserRaw() {
    GovActionId id = new GovActionId(h32(0xbb), 1);
    byte[] gas = snapshotGovActionState(id, stockProcedure(500_000L), 42, 102);
    byte[] cp =
        GovStateCheckpointCodec.encode(
            GovState.EMPTY, VoteDelegationState.EMPTY, OptionalLong.of(42), Map.of(id, gas));
    GovStateCheckpointCodec.GovStateCheckpoint decoded = GovStateCheckpointCodec.decode(cp);
    // Batch b003, 2026-10-13: the current format is 4. It keeps format 3's two snapshot-pulser
    // fields, which this test round-trips, and appends the DRep expiries after them.
    assertEquals(4, GovStateCheckpointCodec.FORMAT_VERSION);
    assertTrue(decoded.snapshotEpoch().isPresent());
    assertEquals(42, decoded.snapshotEpoch().getAsLong());
    assertEquals(1, decoded.snapshotPulserRaw().size());
    assertArrayEquals(gas, decoded.snapshotPulserRaw().get(id));
  }

  @Test
  void theTwoArgEncodeStillWritesFormatThreeWithNoSnapshotPulser() {
    // Every OTHER checkpoint writer (the settled-lag checkpointer, the diagnostics soak engines,
    // the
    // #157 accounting codecs) calls the plain two-arg encode and has no snapshot pulser to persist.
    byte[] cp = GovStateCheckpointCodec.encode(GovState.EMPTY, VoteDelegationState.EMPTY);
    GovStateCheckpointCodec.GovStateCheckpoint decoded = GovStateCheckpointCodec.decode(cp);
    assertTrue(decoded.snapshotEpoch().isEmpty());
    assertTrue(decoded.snapshotPulserRaw().isEmpty());
    assertFalse(decoded.legacyWithoutMajor());
  }

  @Test
  void formatOneAndTwoStillDecodeWithNoSnapshotPulser() {
    // Format 1 (7-arity, GovCheckpointFormat2Test#formatOneStillDecodesAndIsMarkedLegacy's own
    // fixture shape) and format 2 (today's GovCheckpointFormat2Test coverage) both predate the
    // pulser fields; decode must still accept them, unchanged, with the new accessors empty.
    CborWriter w = new CborWriter();
    w.writeArrayHeader(7).writeText("bean-gov-checkpoint").writeUInt(1);
    w.writeMapHeader(0);
    w.writeMapHeader(0);
    w.writeMapHeader(0);
    w.writeMapHeader(0);
    w.writeArrayHeader(0);
    GovStateCheckpointCodec.GovStateCheckpoint v1 = GovStateCheckpointCodec.decode(w.toByteArray());
    assertTrue(v1.legacyWithoutMajor());
    assertTrue(v1.snapshotEpoch().isEmpty());
    assertTrue(v1.snapshotPulserRaw().isEmpty());
  }
}
