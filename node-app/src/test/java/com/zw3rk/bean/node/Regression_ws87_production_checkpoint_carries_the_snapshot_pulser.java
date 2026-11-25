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

import static com.zw3rk.bean.node.Ws39SettledFixtures.SEED;
import static com.zw3rk.bean.node.Ws39SettledFixtures.chain;
import static com.zw3rk.bean.node.Ws39SettledFixtures.point;
import static com.zw3rk.bean.node.Ws39SettledFixtures.sigma;
import static com.zw3rk.bean.node.Ws39SettledFixtures.writeEtaCheckpoint;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointResume;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointStore;
import com.zw3rk.bean.diagnostics.checkpoint.SettledLedgerCheckpointer;
import com.zw3rk.bean.diagnostics.snapshot.SnapshotLedgerStateFactory.GovernanceSeed;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.SnapshotGovState;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.ChainReader.ServedHeader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.node.localclient.SnapshotNodeQueryState;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS87 (supervisor review 2026-10-02): {@code git grep 'GovStateCheckpointCodec.encode(' --
 * '*&#47;src/main/*'} showed every production writer still called the two-arg {@code encode} —
 * including {@link SettledLedgerCheckpointer}, the <b>one</b> production writer whose output a
 * TRUST resume actually reads ({@link LedgerCheckpointResume#restoreGovernance}; {@code
 * PulserFreezeSidecarCodec}, {@code LedgerAccountingGovernanceState}, and {@code
 * LedgerAccountingProvider} also call it, but only as a sub-encoding of their OWN, unrelated
 * checkpoint formats — none of the three is ever read by {@code LedgerCheckpointResume}, confirmed
 * by {@code git grep 'new LedgerCheckpoint('}, which finds exactly one production constructor site:
 * {@code SettledLedgerCheckpointer.java:266}). So the format-3 snapshot-pulser fields the prior
 * WS87 commit added were never populated in production — the feature worked only in a
 * hand-built-checkpoint test.
 *
 * <p>This is the real end-to-end regression, through the REAL writer: a snapshot boot's {@link
 * SettledLedgerCheckpointer} writes a checkpoint (gen 1), a TRUST resume with <b>no</b> {@code
 * snapshotStateBytes} restores governance from it and {@code GetProposals} serves the
 * snapshot-tabled proposal — then (the second-generation variant) THAT resumed run's own settled
 * checkpointer writes a gen-2 checkpoint (still no {@code snapshotStateBytes}), and a THIRD boot
 * resuming from gen 2 still serves it, proving the pulser survives two checkpoint-write/restore
 * cycles, not just one.
 */
final class Regression_ws87_production_checkpoint_carries_the_snapshot_pulser {

  private static final EpochSchedule EPOCHS = EpochSchedule.forNetwork("preview");

  /**
   * The epoch the snapshot's own pulser is in — whatever epoch {@link Ws39SettledFixtures#SEED}'s
   * slot falls in, so this test depends on no separately-guessed epoch arithmetic.
   */
  private static final long SNAPSHOT_EPOCH = EPOCHS.epochOf(SEED.slot());

  private static final GovActionId PROPOSAL_ID =
      new GovActionId(Ws39SettledFixtures.filled(32, 0xaa), 0);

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

  /** A verbatim 7-field {@code GovActionState} as the snapshot's DRep pulser holds it. */
  private static byte[] pulserGovActionState(long proposedIn, long expiresAfter) {
    return new CborWriter()
        .writeArrayHeader(7)
        .writeArrayHeader(2)
        .writeBytes(PROPOSAL_ID.txId())
        .writeUInt(PROPOSAL_ID.index())
        .writeMapHeader(0) // gasCommitteeVotes
        .writeMapHeader(0) // gasDRepVotes
        .writeMapHeader(0) // gasStakePoolVotes
        .writeEncoded(stockProcedure(1_000_000L))
        .writeUInt(proposedIn)
        .writeUInt(expiresAfter)
        .toByteArray();
  }

  /**
   * A minimal, hand-built Mithril-snapshot-shaped {@code state} blob — just enough for {@code
   * SnapshotLoader#loadEpoch} and {@code SnapshotLoader#rawConwayGovState} / {@code
   * SnapshotGovStateLoader#loadPulserGovActionStatesRaw} to navigate to a chosen epoch and a
   * one-proposal DRep pulser, exactly following {@code SnapshotLoader#walkToNewEpochState}'s own
   * documented walk. Every sibling field only ever {@code skipValue}'d by those three readers is
   * written as an empty array — a valid, self-contained, but otherwise-unread CBOR item.
   */
  private static byte[] snapshotStateBytes(long epoch, byte[] gasRaw) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(1); // outer = [1, [ledgerState, headerState]]
    w.writeArrayHeader(2); // [ledgerState, headerState]
    w.writeArrayHeader(1); // ledgerState telescope: one arm (Conway, the current/last era)
    w.writeArrayHeader(2); // arm = [bound, versionedState]
    w.writeArrayHeader(0); // bound (skipped)
    w.writeArrayHeader(2).writeUInt(2); // versionedState = [2, shelleyLedgerState]
    w.writeArrayHeader(2); // shelleyLedgerState = [x0, NewEpochState]
    w.writeArrayHeader(0); // x0 (skipped)
    w.writeArrayHeader(4); // NewEpochState = [nesEL, nesBprev, nesBcur, EpochState]
    w.writeUInt(epoch); // nesEL
    w.writeArrayHeader(0); // nesBprev (skipped)
    w.writeArrayHeader(0); // nesBcur (skipped)
    w.writeArrayHeader(2); // EpochState = [AccountState, LedgerState]
    w.writeArrayHeader(0); // AccountState (skipped)
    w.writeArrayHeader(2); // LedgerState = [CertState, UTxOState]
    w.writeArrayHeader(0); // CertState (skipped)
    w.writeArrayHeader(4); // UTxOState = [utxo, deposited, fees, ConwayGovState]
    w.writeArrayHeader(0); // utxo (skipped)
    w.writeArrayHeader(0); // deposited (skipped)
    w.writeArrayHeader(0); // fees (skipped)
    // ConwayGovState = [proposals, committee, constitution, curPParams, prevPParams,
    //                   futurePParams, dRepPulsingState]
    w.writeArrayHeader(7);
    for (int i = 0; i < 6; i++) {
      w.writeArrayHeader(0); // proposals..futurePParams (skipped by loadPulserGovActionStatesRaw)
    }
    // dRepPulsingState's declared length must match what is ACTUALLY written here: unlike the
    // outer navigation (which only ever reads/skips an EXACT position and never needs to fully
    // parse a sibling), rawConwayGovState's own r.readRawItem() recursively walks this WHOLE
    // ConwayGovState subtree to find its byte span, so every declared length inside it must be
    // honest — RatifyState (dRepPulsingState's 2nd element) is simply never written, so this
    // declares 1, not 2.
    w.writeArrayHeader(1); // dRepPulsingState = [PulsingSnapshot] (RatifyState omitted — never
    // read by loadPulserGovActionStatesRaw, which only ever reads dRepPulsingState's 1st element)
    w.writeArrayHeader(1); // PulsingSnapshot = [psProposals] (psDRepDistr/psDRepState/psPoolDistr
    // omitted likewise — never read)
    w.writeArrayHeader(1); // psProposals: one proposal
    w.writeEncoded(gasRaw);
    return w.toByteArray();
  }

  private static ChainReader stubReader(long tipSlot) {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(new Point(tipSlot, Ws39SettledFixtures.filled(32, 0x01)), 0);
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

  /** The TRUST path of {@code buildGovernance} only needs a non-null overlay. */
  private static final class InertUtxo implements LiveUtxo {
    @Override
    public Map<Transaction.Input, com.zw3rk.bean.ledger.conway.UtxoEntry> liveView() {
      return Map.of();
    }

    @Override
    public void forEachLiveOutput(LiveOutputVisitor visitor) {}

    @Override
    public LedgerPoint currentPoint() {
      return null;
    }

    @Override
    public void attachBaseStore(com.zw3rk.bean.storage.RawUtxoStore base) {}

    @Override
    public void persist() {}

    @Override
    public void reset(LedgerPoint base) {}

    @Override
    public byte[] byTxIn(byte[] txInSetCbor) {
      return new byte[0];
    }

    @Override
    public byte[] byAddress(byte[] addressSetCbor) {
      return new byte[0];
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  private static final GovernanceSeed GOV_SEED =
      new GovernanceSeed(
          new SnapshotGovState(
              GovState.EMPTY,
              Map.of(),
              Ratio.of(1, 2),
              Map.of(),
              List.of(Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()),
              new DRepStakeDistribution(Map.of()),
              Map.of(),
              Map.of()),
          Map.of(),
          Map.of(),
          EPOCHS,
          SNAPSHOT_EPOCH,
          0L);

  /** {@code GetProposals} for an empty requested-id set, served from {@code s}. */
  private static byte[] proposalsCbor(SnapshotNodeQueryState s) {
    return s.proposalsCbor(new CborWriter().writeArrayHeader(0).toByteArray());
  }

  @Test
  void aTrustResumeWithoutSnapshotBytesServesItFromTheProductionCheckpoint(@TempDir Path dir)
      throws Exception {
    byte[] gas = pulserGovActionState(SNAPSHOT_EPOCH, SNAPSHOT_EPOCH + 60);
    byte[] snapshotBytes = snapshotStateBytes(SNAPSHOT_EPOCH, gas);

    // Gen 1: a snapshot boot's settled checkpointer, seeded with the snapshot pulser exactly as
    // GovernanceBoot.buildGovernance's own fresh-boot branch now seeds the live tracker.
    GovernanceTracker settled =
        LedgerStage.settledGovernance(
            Optional.empty(),
            GOV_SEED,
            VoteDelegationState.EMPTY,
            EPOCHS,
            () -> 0L,
            Optional.empty(),
            snapshotBytes);
    try (var db = chain(dir.resolve("chain1"), new long[] {101, 102}, new byte[][][] {{}, {}})) {
      SettledLedgerCheckpointer checkpointer =
          new SettledLedgerCheckpointer(sigma(), settled, dir, SEED);
      LedgerPoint settledAt = point(db, 0);
      writeEtaCheckpoint(dir, settledAt);
      assertTrue(checkpointer.advance(db).isPresent(), "fixture: gen-1 checkpoint is written");
    }

    // Gen-2 boot: TRUST resume, NO snapshotStateBytes. GovernanceBoot.buildGovernance's own
    // sigmaResume wiring must bind GetProposals straight from the checkpoint's format-3 fields.
    LedgerCheckpointResume.Validated validated =
        new LedgerCheckpointResume.Validated(
            LedgerCheckpointStore.load(dir).orElseThrow(), SEED); // settledPoint is unread by
    // restoreGovernance, which only reads checkpoint().governance()
    SnapshotNodeQueryState s = new SnapshotNodeQueryState(null, null, stubReader(SEED.slot()));
    GovernanceBoot.buildGovernance(
        null,
        s,
        "preview",
        SEED,
        true,
        new InertUtxo(),
        Optional.of(validated),
        null,
        null,
        () -> 0L,
        Optional.empty(),
        Optional.empty(),
        (epoch, pp) -> {},
        Optional.empty());
    // No RATIFY freeze exists yet under this process (no boundary crossed) — the live-GovState
    // fallback is the only OTHER source bindLiveLedgerIntoQueries would ever reach, and it
    // deliberately excludes a proposal whose proposedIn is not before the tip's own epoch.
    s.bindPulserProposals(epoch -> Optional.empty(), EPOCHS::epochOf);

    // One proposal, definite-length (<=23): StakingQueryCodec#encodeProposals's own wire form.
    byte[] expected = new CborWriter().writeArrayHeader(1).writeEncoded(gas).toByteArray();
    assertArrayEquals(
        expected,
        proposalsCbor(s),
        "GetProposals serves the snapshot-tabled proposal byte-exact after a TRUST resume with no"
            + " snapshot bytes, from the checkpoint the REAL SettledLedgerCheckpointer wrote");
  }

  @Test
  void aSecondGenerationCheckpointCarriesThePulserForwardWithNoSnapshotBytesEitherTime(
      @TempDir Path dir) throws Exception {
    byte[] gas = pulserGovActionState(SNAPSHOT_EPOCH, SNAPSHOT_EPOCH + 60);
    byte[] snapshotBytes = snapshotStateBytes(SNAPSHOT_EPOCH, gas);

    // Gen 1: identical to the single-generation test above.
    GovernanceTracker settled1 =
        LedgerStage.settledGovernance(
            Optional.empty(),
            GOV_SEED,
            VoteDelegationState.EMPTY,
            EPOCHS,
            () -> 0L,
            Optional.empty(),
            snapshotBytes);
    try (var db1 = chain(dir.resolve("chain1"), new long[] {101, 102}, new byte[][][] {{}, {}})) {
      SettledLedgerCheckpointer checkpointer1 =
          new SettledLedgerCheckpointer(sigma(), settled1, dir, SEED);
      writeEtaCheckpoint(dir, point(db1, 0));
      assertTrue(checkpointer1.advance(db1).isPresent(), "fixture: gen-1 checkpoint is written");
    }

    // Gen 2: a TRUST resume from gen 1 (NO snapshotStateBytes) that is ITSELF a settled
    // checkpointer, carrying the pulser forward (LedgerStage.settledGovernance's resume branch)
    // and writing its OWN checkpoint over the same directory — still with no snapshotStateBytes.
    LedgerCheckpointResume.Validated gen1 =
        new LedgerCheckpointResume.Validated(
            LedgerCheckpointStore.load(dir).orElseThrow(), SEED); // settledPoint is unread by
    // restoreGovernance, which only reads checkpoint().governance()
    GovernanceTracker settled2 =
        LedgerStage.settledGovernance(
            Optional.of(gen1),
            GOV_SEED,
            VoteDelegationState.EMPTY,
            EPOCHS,
            () -> 0L,
            Optional.empty(),
            null); // no snapshotStateBytes this generation either
    try (var db2 =
        chain(
            dir.resolve("chain2"),
            new long[] {101, 102, 103, 104},
            new byte[][][] {{}, {}, {}, {}})) {
      SettledLedgerCheckpointer checkpointer2 =
          new SettledLedgerCheckpointer(sigma(), settled2, dir, SEED);
      writeEtaCheckpoint(dir, point(db2, 2));
      assertTrue(checkpointer2.advance(db2).isPresent(), "fixture: gen-2 checkpoint is written");
    }

    // Gen 3: a TRUST resume from gen 2 — still no snapshotStateBytes. The pulser must have
    // survived TWO checkpoint-write/restore cycles, not just one.
    LedgerCheckpointResume.Validated gen2 =
        new LedgerCheckpointResume.Validated(
            LedgerCheckpointStore.load(dir).orElseThrow(),
            SEED); // settledPoint is unread, as above
    SnapshotNodeQueryState s = new SnapshotNodeQueryState(null, null, stubReader(SEED.slot()));
    GovernanceBoot.buildGovernance(
        null,
        s,
        "preview",
        SEED,
        true,
        new InertUtxo(),
        Optional.of(gen2),
        null,
        null,
        () -> 0L,
        Optional.empty(),
        Optional.empty(),
        (epoch, pp) -> {},
        Optional.empty());
    s.bindPulserProposals(epoch -> Optional.empty(), EPOCHS::epochOf);

    byte[] expected = new CborWriter().writeArrayHeader(1).writeEncoded(gas).toByteArray();
    assertArrayEquals(
        expected,
        proposalsCbor(s),
        "a THIRD boot, resuming from a checkpoint a TRUST-resumed (snapshot-byte-less) run itself"
            + " wrote, still serves the snapshot-tabled proposal byte-exact");
  }
}
