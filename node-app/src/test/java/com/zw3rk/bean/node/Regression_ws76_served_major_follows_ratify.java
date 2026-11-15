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
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.node.localclient.SnapshotNodeQueryState;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS76 F2 (owner decision 2026-10-01: "follow the RATIFY monitor"): on a snapshot boot WITHOUT
 * {@code -Dcardano.bean.ratify.enact} (=false, the escape hatch since C5-PP made it the default),
 * the protocol major the RATIFY monitor enacts at a boundary must reach every consumer the major
 * governs — the served pparams (which the forge stamps its headers from), the block validator and
 * the mempool — exactly as it already reaches the governance tracker ({@code
 * GovernanceBoot.buildRatifyMonitor}'s sink, {@code adoptDelegatedProtocolMajor}). Before, only the
 * one-shot enactor at {@code bootstrapEpoch + 1} wrote the served pparams without the flag, so
 * every later hard fork (mainnet 11 at epoch 644, preprod 294, preview 1291 — Koios {@code
 * epoch_params}) was never followed until a re-seed. Every other deferred parameter stays as it is.
 *
 * <p>Fixture: one HardForkInitiation 10 → 11 with every voting threshold zero and a healthy
 * committee (the {@code Regression_ws41_m1_*} shape). The first monitored boundary, {@link #E},
 * takes the snapshot's own outcome (nothing enacted), as on a snapshot boot; the pulser frozen on
 * entering {@link #E} then enacts the hard fork at {@link #E}{@code + 1}, a boundary after the
 * snapshot's.
 */
final class Regression_ws76_served_major_follows_ratify {

  private static final String PROPERTY = "cardano.bean.ratify.enact";
  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);
  private static final long BOOTSTRAP = 4;
  private static final long E = BOOTSTRAP + 1;
  private static final int OLD_MAJOR = 10;
  private static final int NEW_MAJOR = 11;
  private static final long DEPOSIT = 200;

  private String previous;

  @BeforeEach
  void unsetTheFlag() {
    previous = System.getProperty(PROPERTY);
    // C5-PP: ON by default since 2026-11-14; these cases pin the =false escape hatch.
    System.setProperty(PROPERTY, "false");
  }

  @AfterEach
  void restoreTheFlag() {
    if (previous != null) {
      System.setProperty(PROPERTY, previous);
    }
  }

  private record Boot(
      SnapshotNodeQueryState served,
      BlockValidator blocks,
      Mempool mempool,
      GovernanceTracker governance,
      RatifyMonitor monitor) {}

  private static Boot boot(Path dir, GovAction action) throws IOException {
    Path state = dir.resolve("state");
    SnapshotBootFixture.writeState(state);
    SnapshotNodeQueryState served = new SnapshotNodeQueryState(Files.readAllBytes(state), null);
    served.enact(pparams(OLD_MAJOR)); // the snapshot's enacted major: 10
    ProtocolParams params = SnapshotLoader.protocolParamsFromArray(pparams(OLD_MAJOR));
    BlockValidator blocks = new BlockValidator(new HashMap<>(), params, 0, true);
    blocks.setEpochOfSlot(EPOCHS::epochOf);
    Mempool mempool = new Mempool(new HashMap<>(), params, 0, 1 << 20);
    mempool.setProtocolMajor(OLD_MAJOR);
    GovernanceTracker governance =
        new GovernanceTracker(
            GovState.seeded(Map.of(proposalId(), procedure(action)), Map.of()),
            VoteDelegationState.EMPTY);
    GovernanceBoot.RatifySeed seed =
        new GovernanceBoot.RatifySeed(
            EPOCHS,
            BOOTSTRAP,
            GovRelation.ROOT,
            served::protocolParametersCbor, // the snapshot arm reads the served pparams
            bestEffortInputs(),
            pp -> {
              /* the snapshot arm discards the candidate */
            },
            "snapshot",
            (g, o) -> {
              /* nothing else consumes the outcome in this fixture */
            });
    RatifyMonitor monitor =
        GovernanceBoot.buildRatifyMonitor(
            seed, governance, new LedgerStateTracker(), served, blocks, mempool);
    // As the snapshot arm does: the first boundary takes the snapshot's own outcome (nothing
    // enacted), and the pulser frozen on entering E decides the hard fork for E + 1.
    monitor.seedSnapshotOutcome(
        E, new RatifyLoop.Outcome(pparams(OLD_MAJOR), GovRelation.ROOT, List.of(), List.of()));
    monitor.applyBlock(point(E), new byte[0]); // the tip enters E; the pulser is frozen
    return new Boot(served, blocks, mempool, governance, monitor);
  }

  private static int servedMajor(Boot b) {
    return Math.toIntExact(Enact.protocolVersionOf(b.served().protocolParametersCbor()).major());
  }

  /**
   * (−) The first block of the hard-fork epoch is judged under the new major BEFORE it is applied:
   * upstream ticks across the boundary first, and without the flag the decided major is still the
   * monitor's.
   */
  @Test
  void theCrossingBlockIsJudgedUnderTheEnactedMajor(@TempDir Path dir) throws IOException {
    Boot b = boot(dir, hardFork());
    assertEquals("false", System.getProperty(PROPERTY));

    assertEquals(NEW_MAJOR, b.blocks().rulesForSlot(slot(E + 1)).major());
    assertEquals(OLD_MAJOR, b.blocks().rulesForSlot(slot(E)).major(), "the tip's own epoch");
  }

  /**
   * (−) Crossing the enacting boundary moves the served major, the validator's, the mempool's and
   * (as before) the governance tracker's to 11 — and nothing else in the served pparams.
   */
  @Test
  void crossingTheBoundaryServesAndJudgesUnderTheNewMajor(@TempDir Path dir) throws IOException {
    Boot b = boot(dir, hardFork());
    byte[] before = b.served().protocolParametersCbor();

    b.monitor().applyBlock(point(E + 1), new byte[0]);

    assertEquals(NEW_MAJOR, servedMajor(b), "served pparams (and with them the forge's stamp)");
    assertEquals(NEW_MAJOR, b.blocks().enactedProtocolMajorOrDefault(), "block validator");
    assertEquals(NEW_MAJOR, b.mempool().protocolMajor(), "mempool");
    assertEquals(
        java.util.Arrays.toString(Enact.applyHardFork(before, new ProtocolVersion(NEW_MAJOR, 0))),
        java.util.Arrays.toString(b.served().protocolParametersCbor()),
        "only the protocol version changed in the served pparams");
  }

  /** (−) A rollback across that boundary puts the old major back everywhere. */
  @Test
  void aRollbackAcrossTheBoundaryRestoresTheOldMajor(@TempDir Path dir) throws IOException {
    Boot b = boot(dir, hardFork());
    b.monitor().applyBlock(point(E + 1), new byte[0]);
    assertEquals(NEW_MAJOR, servedMajor(b));

    b.monitor().rollbackTo(new LedgerPoint(slot(E) + 1, new byte[32]));

    assertEquals(OLD_MAJOR, servedMajor(b), "served pparams");
    assertEquals(OLD_MAJOR, b.blocks().enactedProtocolMajorOrDefault(), "block validator");
    assertEquals(OLD_MAJOR, b.mempool().protocolMajor(), "mempool");
    assertEquals(
        OLD_MAJOR,
        b.blocks().rulesForSlot(slot(E)).major(),
        "a block of the earlier epoch, re-judged after the rollback");
  }

  /**
   * (+) A boundary that enacts no hard fork changes nothing the flag still defers: a parameter
   * change stays monitor-only, and the major stays where it was.
   */
  @Test
  void aParameterChangeStaysDeferredWithoutTheFlag(@TempDir Path dir) throws IOException {
    Boot b = boot(dir, depositChange());
    byte[] before = b.served().protocolParametersCbor();

    b.monitor().applyBlock(point(E + 1), new byte[0]);

    assertEquals(
        java.util.Arrays.toString(before),
        java.util.Arrays.toString(b.served().protocolParametersCbor()),
        "the served pparams are untouched without -D" + PROPERTY);
    assertEquals(OLD_MAJOR, b.blocks().enactedProtocolMajorOrDefault());
    assertEquals(OLD_MAJOR, b.mempool().protocolMajor());
  }

  // ---- fixture -------------------------------------------------------------------------------

  private static GovAction hardFork() {
    return new GovAction.HardForkInitiation(Optional.empty(), new ProtocolVersion(NEW_MAJOR, 0));
  }

  private static GovAction depositChange() {
    byte[] update = new CborWriter().writeMapHeader(1).writeUInt(30).writeUInt(100).toByteArray();
    return new GovAction.ParameterChange(Optional.empty(), update, Optional.empty());
  }

  private static java.util.function.LongFunction<Inputs> bestEffortInputs() {
    return epoch ->
        new Inputs(
            new DRepStakeDistribution(Map.of()),
            cred -> false,
            List.of(),
            0L,
            // healthy: committeeGate auto-rejects an unhealthy, non-bootstrap committee.
            new CommitteeState(List.of(), Ratio.ZERO, false, true),
            id -> 1_000_000L,
            GovernanceEnactment.UNBOUNDED_TREASURY);
  }

  private static ProposalProcedure procedure(GovAction action) {
    return new ProposalProcedure(0, new byte[0], action);
  }

  private static GovActionId proposalId() {
    byte[] tx = new byte[32];
    tx[0] = 7;
    return new GovActionId(tx, 0);
  }

  private static long slot(long epoch) {
    return EPOCHS.shelleyFirstSlot()
        + (epoch - EPOCHS.shelleyFirstEpoch()) * EPOCHS.shelleyEpochLength();
  }

  private static LedgerPoint point(long epoch) {
    return new LedgerPoint(slot(epoch), new byte[32]);
  }

  /** Conway PParams, 31 fields, every voting threshold zero (the ws41 fixture's array). */
  private static byte[] pparams(int major) {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i <= 8; i++) {
      w.writeUInt(0); // 0..8 minFeeA .. nOpt
    }
    zeroRational(w); // 9 a0
    zeroRational(w); // 10 rho
    zeroRational(w); // 11 tau
    w.writeArrayHeader(2).writeUInt(major).writeUInt(0); // 12 protocolVersion
    w.writeUInt(0); // 13 minPoolCost
    w.writeUInt(0); // 14 coinsPerUTxOByte
    w.writeMapHeader(0); // 15 costModels
    w.writeArrayHeader(2); // 16 prices
    zeroRational(w);
    zeroRational(w);
    w.writeArrayHeader(2).writeUInt(0).writeUInt(0); // 17 maxTxExUnits
    w.writeArrayHeader(2).writeUInt(0).writeUInt(0); // 18 maxBlockExUnits
    w.writeUInt(0); // 19 maxValSize
    w.writeUInt(0); // 20 collateralPercentage
    w.writeUInt(0); // 21 maxCollateralInputs
    zeroThresholds(w, 5); // 22 poolVotingThresholds
    zeroThresholds(w, 10); // 23 dRepVotingThresholds
    w.writeUInt(0); // 24 committeeMinSize
    w.writeUInt(0); // 25 committeeMaxTermLength
    w.writeUInt(0); // 26 govActionLifetime
    w.writeUInt(DEPOSIT); // 27 govActionDeposit
    w.writeUInt(0); // 28 dRepDeposit
    w.writeUInt(0); // 29 dRepActivity
    zeroRational(w); // 30 minFeeRefScriptCostPerByte
    return w.toByteArray();
  }

  private static void zeroThresholds(CborWriter w, int n) {
    w.writeArrayHeader(n);
    for (int i = 0; i < n; i++) {
      zeroRational(w);
    }
  }

  private static void zeroRational(CborWriter w) {
    w.writeTag(30).writeArrayHeader(2).writeUInt(0).writeUInt(1);
  }
}
