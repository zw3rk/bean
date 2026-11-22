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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.node.localclient.SnapshotNodeQueryState;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * HC21 F5 (HARDEN review 2026-11-21): the served parameters per epoch ({@link
 * SnapshotNodeQueryState#protocolParametersInEpoch}, what a past-point acquire answers {@code
 * GetCurrentPParams} from) were keyed by the epoch of the chain store's tip when an enactment
 * arrived, and the first enactment kept the array served before it under {@code Long.MIN_VALUE}.
 *
 * <ul>
 *   <li>A boundary folded while the chain store leads the ledger by an epoch (catch-up) was keyed
 *       one epoch late: a point in the enacting epoch read the parent epoch's array.
 *   <li>A TRUST resume hands the served parameters the latest enacted array at boot (WS46 / WS49).
 *       Keyed by the restart tip's epoch, with the snapshot file's array below it, a restart within
 *       k blocks after a boundary served the snapshot file's array at every window point of the
 *       epoch before.
 * </ul>
 *
 * <p>Fix: a folded enactment is keyed by the epoch it puts the array in force for (the enact sink's
 * {@code effectiveEpoch}), and a boot-time enactment is the array in force for the whole retained
 * window. Fixtures: the {@code Regression_ws76_served_major_follows_ratify} shape through the real
 * {@link GovernanceBoot#buildRatifyMonitor}, and the {@code
 * Regression_ws49_trust_resume_serves_the_latest_enacted_pparams} resume.
 */
final class Regression_hc21_f5_pparams_history_keyed_by_the_folded_epoch {

  private static final String PROPERTY = "cardano.bean.ratify.enact";
  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);
  private static final long BOOTSTRAP = 4;
  private static final long E = BOOTSTRAP + 1;
  private static final int OLD_MAJOR = 10;
  private static final int NEW_MAJOR = 11;

  private String previous;

  @BeforeEach
  void saveTheFlag() {
    previous = System.getProperty(PROPERTY);
  }

  @AfterEach
  void restoreTheFlag() {
    if (previous != null) {
      System.setProperty(PROPERTY, previous);
    } else {
      System.clearProperty(PROPERTY);
    }
  }

  /**
   * (−) Flag-default recurring enactment ({@code consensusParamsSink}): the boundary into {@code
   * E+1} is folded while the chain store's tip is already in {@code E+2}. A point in {@code E+1}
   * answers the enacted array, a point in {@code E} the parent's.
   */
  @Test
  void aParameterChangeFoldedWhileTheChainStoreLeadsIsKeyedByItsOwnEpoch(@TempDir Path dir)
      throws IOException {
    System.clearProperty(PROPERTY); // ON by default (C5-PP)
    AtomicLong chainTip = new AtomicLong(slot(E) + 1);
    Boot b = boot(dir, depositChange(), chainTip);
    byte[] parent = b.served().protocolParametersCbor();

    chainTip.set(slot(E + 2) + 5); // catch-up: the chain store is an epoch ahead of the fold
    b.monitor().applyBlock(point(E + 1), new byte[0]);
    byte[] enacted = b.served().protocolParametersCbor();
    assertTrue(
        !java.util.Arrays.equals(parent, enacted), "fixture: the boundary enacts the change");

    assertArrayEquals(enacted, b.served().protocolParametersInEpoch(E + 1), "the enacting epoch");
    assertArrayEquals(parent, b.served().protocolParametersInEpoch(E), "the epoch before it");
  }

  /**
   * (−) Without the flag only the major follows ({@code enactedMajorSink}, WS76 F2): the same
   * keying for the hard fork's served array.
   */
  @Test
  void aHardForkFoldedWhileTheChainStoreLeadsIsKeyedByItsOwnEpoch(@TempDir Path dir)
      throws IOException {
    System.setProperty(PROPERTY, "false");
    AtomicLong chainTip = new AtomicLong(slot(E) + 1);
    Boot b = boot(dir, hardFork(), chainTip);
    byte[] parent = b.served().protocolParametersCbor();

    chainTip.set(slot(E + 2) + 5);
    b.monitor().applyBlock(point(E + 1), new byte[0]);

    assertArrayEquals(
        Enact.applyHardFork(parent, new ProtocolVersion(NEW_MAJOR, 0)),
        b.served().protocolParametersInEpoch(E + 1),
        "the hard-fork epoch");
    assertArrayEquals(parent, b.served().protocolParametersInEpoch(E), "the epoch before it");
  }

  /**
   * (+) A rollback across the boundary puts the parent's array back for the epoch before, and the
   * re-crossed boundary keys the array it enacts again.
   */
  @Test
  void aRollbackAcrossTheBoundaryAndTheRecrossKeepTheHistoryExact(@TempDir Path dir)
      throws IOException {
    System.clearProperty(PROPERTY);
    AtomicLong chainTip = new AtomicLong(slot(E + 1) + 1);
    Boot b = boot(dir, depositChange(), chainTip);
    byte[] parent = b.served().protocolParametersCbor();
    b.monitor().applyBlock(point(E + 1), new byte[0]);
    byte[] enacted = b.served().protocolParametersCbor();

    b.monitor().rollbackTo(new LedgerPoint(slot(E) + 1, new byte[32]));

    assertArrayEquals(parent, b.served().protocolParametersCbor(), "served after the rollback");
    assertArrayEquals(parent, b.served().protocolParametersInEpoch(E), "the epoch before");

    b.monitor().applyBlock(point(E + 1), new byte[0]);

    assertArrayEquals(enacted, b.served().protocolParametersInEpoch(E + 1), "re-crossed");
    assertArrayEquals(parent, b.served().protocolParametersInEpoch(E), "the epoch before");
  }

  /**
   * (−) The review's case: a TRUST resume at a settled point in epoch 5 while the restart tip is in
   * epoch 6 (a restart within k blocks after the boundary). The freeze's array is what every window
   * point of epoch 5 was under, not the snapshot file's.
   */
  @Test
  void aBootEnactAfterARestartNearABoundaryCoversTheEpochBeforeTheTip(@TempDir Path dir)
      throws IOException {
    System.clearProperty(PROPERTY);
    AtomicLong chainTip = new AtomicLong(610); // epoch 6: ten slots past the boundary
    Resume r = new Resume(dir, chainTip);

    assertTrue(r.resumeOneShot(520), "fixture: epoch 5 is past the one-shot's boundary");
    r.installFreezeAndResumeFromIt(5, EPOCH5_PP);

    assertArrayEquals(EPOCH5_PP, r.served.protocolParametersCbor(), "served now");
    assertArrayEquals(EPOCH5_PP, r.served.protocolParametersInEpoch(5), "a window point in 5");
    assertArrayEquals(EPOCH5_PP, r.served.protocolParametersInEpoch(6), "a window point in 6");
  }

  // ---- fixture: the recurring monitor (Regression_ws76 shape) ---------------------------------

  private record Boot(SnapshotNodeQueryState served, RatifyMonitor monitor) {}

  private static Boot boot(Path dir, GovAction action, AtomicLong chainTip) throws IOException {
    Path state = dir.resolve("state");
    SnapshotBootFixture.writeState(state);
    SnapshotNodeQueryState served =
        new SnapshotNodeQueryState(Files.readAllBytes(state), reader(chainTip));
    served.enact(pparams(OLD_MAJOR)); // the snapshot's enacted major: 10 (before any schedule)
    served.bindPulserProposals(epoch -> Optional.empty(), EPOCHS::epochOf);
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
            served::protocolParametersCbor,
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
    monitor.seedSnapshotOutcome(
        E, new RatifyLoop.Outcome(pparams(OLD_MAJOR), GovRelation.ROOT, List.of(), List.of()));
    monitor.applyBlock(point(E), new byte[0]); // the tip enters E; the pulser is frozen
    return new Boot(served, monitor);
  }

  private static ChainReader reader(AtomicLong tipSlot) {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(new Point(tipSlot.get(), new byte[32]), tipSlot.get());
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
    w.writeUInt(200); // 27 govActionDeposit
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

  // ---- fixture: the TRUST resume (Regression_ws49 shape), served by a real query state --------

  private static final long BOOTSTRAP_EPOCH = 2;
  private static final byte[] SNAPSHOT_PP = nOpt(9, 500);
  private static final byte[] EPOCH3_PP = nOpt(9, 510);
  private static final byte[] EPOCH5_PP = nOpt(10, 530);

  private static final class Resume {
    final SnapshotNodeQueryState served;
    final Mempool mempool = new Mempool(new HashMap<>(), new ProtocolParams(0, 0), -1, 1 << 20);
    final BlockValidator validator =
        new BlockValidator(new HashMap<>(), new ProtocolParams(0, 0), -1, true);
    final GovernanceTracker gov;
    final GovernanceEnactor enactor;
    final RatifyMonitor monitor;

    Resume(Path dir, AtomicLong chainTip) throws IOException {
      Path state = dir.resolve("state");
      SnapshotBootFixture.writeState(state);
      served = new SnapshotNodeQueryState(Files.readAllBytes(state), reader(chainTip));
      served.enact(SNAPSHOT_PP); // the snapshot's served array (before any schedule is bound)
      served.bindPulserProposals(epoch -> Optional.empty(), EPOCHS::epochOf);
      gov = new GovernanceTracker(GovState.EMPTY, VoteDelegationState.EMPTY);
      enactor =
          GovernanceEnactor.pointAware(
              EPOCHS,
              BOOTSTRAP_EPOCH,
              emptySeed(),
              Map.of(),
              0,
              gov::govState,
              served::protocolParametersCbor,
              () -> 0L,
              GovernanceBoot.oneShotEnactSink(
                  validator, mempool, (epoch, pp) -> {}, served::enact, gov));
      enactor.adoptSnapshotRatifyState(
          new com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.DecodedRatifyState(
              EPOCH3_PP, 0L, GovRelation.ROOT, List.of(), List.of(), false));
      monitor =
          RatifyMonitor.pointAware(
              EPOCHS,
              BOOTSTRAP_EPOCH,
              GovRelation.ROOT,
              () -> GovState.EMPTY,
              () -> VoteDelegationState.EMPTY,
              c -> 0L,
              Map::of,
              served::protocolParametersCbor,
              epoch -> emptyInputs(),
              (epoch, pp) -> {});
    }

    /** As {@code GovernanceBoot.buildGovernance} wires the WS46 resume. */
    boolean resumeOneShot(long settledSlot) {
      return GovernanceBoot.resumeOneShot(
          enactor, new LedgerPoint(settledSlot, new byte[32]), validator, mempool, served::enact);
    }

    /** As {@code ValidationStage.arm} wires the WS49 resume after the freeze installs. */
    void installFreezeAndResumeFromIt(long epoch, byte[] pp) {
      byte[] payload =
          PulserFreezeSidecarCodec.encode(
              epoch, GovState.EMPTY, emptyInputs(), pp, GovRelation.ROOT);
      Point settled = Point.at(epoch * 100 + 20, new byte[32]);
      assertTrue(monitor.installPulserSidecar(settled, payload), "fixture: the freeze installs");
      monitor
          .installedPParams(epoch)
          .ifPresent(
              installed ->
                  GovernanceBoot.resumeFromFreeze(
                      Enact.ratifyEnactConfigured(),
                      enactor,
                      new LedgerPoint(settled.slotNo(), settled.hash()),
                      epoch,
                      validator,
                      mempool,
                      served::protocolParametersCbor,
                      served::enact,
                      installed));
    }
  }

  private static Inputs emptyInputs() {
    return new Inputs(
        new DRepStakeDistribution(Map.of()),
        cred -> false,
        List.of(),
        0L,
        new CommitteeState(List.of(), Ratio.ZERO, false, false),
        id -> 0L,
        0L);
  }

  private static com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.SnapshotGovState emptySeed() {
    return new com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.SnapshotGovState(
        GovState.EMPTY,
        Map.of(),
        Ratio.of(1, 2),
        Map.of(),
        List.of(Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()),
        new DRepStakeDistribution(Map.of()),
        Map.of(),
        Map.of());
  }

  /** The deployed-Conway baseline at protocol major {@code major} with {@code nOpt} (key 8). */
  private static byte[] nOpt(long major, long nOpt) {
    byte[] update = new CborWriter().writeMapHeader(1).writeUInt(8).writeUInt(nOpt).toByteArray();
    return Enact.applyHardFork(
        Enact.applyParameterChange(
            com.zw3rk.bean.ledger.conway.ConwayProtocolParams.pparams(), update),
        new ProtocolVersion(major, 0));
  }
}
