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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.diagnostics.checkpoint.PulserFreezeSidecarStore;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeMember;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.network.protocols.Point;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongFunction;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * WS26 constraint 2026-09-29. {@code decidedPParamsForEpoch(E+1)} is the array a fork block in
 * epoch E+1 is judged under. It enacts the freeze stored for E. A mid-epoch resume must still have
 * that freeze: the sidecar installs it, and a fresh fold that replays the boundary into E stores
 * the same bytes. A monitor that does neither leaves E+1 empty. Missing stays unavailable, not the
 * live tip's latest array.
 *
 * <p>Does not edit {@code Regression_l_a4r_ahead_later_boundary}. That class folds the boundary
 * forward. This one resumes it.
 */
final class Regression_ws30_freeze_liveness {

  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);

  /** Last epoch that is not monitored. The boundary into {@code E - 1} is the first one. */
  private static final long BOOTSTRAP = 4;

  /** Tip epoch. The checkpoint is a block inside this epoch, after its boundary. */
  private static final long E = 6;

  private static final long NEXT = E + 1;

  private static final int OLD_MAJOR = 10;

  /** A hard fork ratified from votes cast during E. The restored freeze must not enact it. */
  private static final int IN_EPOCH_MAJOR = 12;

  private static final long OLD_DEPOSIT = 200;

  /** Enacted at E+1 from the freeze taken on entry to E. The live tip still has the old deposit. */
  private static final long NEW_DEPOSIT = 100;

  /** The resume monitor's own served array. Judgement must not read it. */
  private static final long LIVE_CAPTURE_DEPOSIT = 999;

  /**
   * With the sidecar, a mid-E resume judges E+1 under the frozen deposit. Without it, TRUST is
   * refused, a fresh fold of the boundary into E yields the same bytes, and a monitor that neither
   * installs nor replays that boundary leaves the fork empty.
   */
  @Test
  void midEpochResumeKeepsTheFreezeTheNextEpochIsJudgedUnder() throws Exception {
    byte[] folded = foldBoundaryIntoE().decidedPParamsForEpoch(NEXT).orElseThrow();
    assertEquals(NEW_DEPOSIT, depositOf(folded), "the fold enacts the new deposit at E+1");
    assertEquals(OLD_MAJOR, Enact.protocolVersionOf(folded).major());

    Point mid = Point.at(slot(E) + 40, filled(32, 9));
    Path dir = Files.createTempDirectory("ws30-freeze-liveness");
    try {
      assertFalse(
          RatifyMonitor.checkpointCarriesPulserFreeze(dir, mid),
          "a checkpoint point with no sidecar must not TRUST-resume");

      RatifyMonitor source = foldBoundaryIntoE();
      byte[] payload = source.exportPulserSidecar(mid).orElseThrow();
      PulserFreezeSidecarStore.write(dir, mid, payload);
      assertTrue(RatifyMonitor.checkpointCarriesPulserFreeze(dir, mid));

      AtomicReference<GovState> inEpoch = new AtomicReference<>(voted(inEpochHardFork()));
      RatifyMonitor resumed = monitor(inEpoch, () -> pparams(OLD_MAJOR, LIVE_CAPTURE_DEPOSIT));
      assertTrue(
          resumed.installPulserSidecar(mid, PulserFreezeSidecarStore.load(dir, mid).orElseThrow()),
          "the sidecar is the freeze for this checkpoint epoch");
      resumed.applyBlock(point(E, 40), new byte[0]);
      assertEquals(E, resumed.observedTipEpoch().orElseThrow(), "the resume is mid-E");

      byte[] decided = resumed.decidedPParamsForEpoch(NEXT).orElseThrow();
      assertArrayEquals(folded, decided, "the installed freeze enacts the same bytes as the fold");
      assertEquals(NEW_DEPOSIT, depositOf(decided));
      assertEquals(
          OLD_MAJOR,
          Enact.protocolVersionOf(decided).major(),
          "votes cast during E are not in the restored freeze");
      assertNotEquals(LIVE_CAPTURE_DEPOSIT, depositOf(decided));

      BlockValidator live = liveTip(resumed);
      assertEquals(
          OLD_DEPOSIT,
          live.protocolParams().govActionDeposit(),
          "the live tip's latest array still has the old deposit");
      ConwayBlockBody body = proposalPaying(NEW_DEPOSIT);
      BlockValidator fork = live.forkForEpoch(NEXT, utxoFor(body), null, null, null).orElseThrow();
      assertEquals(
          NEW_DEPOSIT,
          fork.protocolParams().govActionDeposit(),
          "E+1 is judged under the decided bytes, not the live tip's latest array");
      assertEquals(OLD_MAJOR, fork.enactedProtocolMajorOrDefault());
      assertEquals(
          List.of(),
          fork.divergences(slot(NEXT), body),
          "a proposal that pays the decided deposit must pass");

      byte[] refolded = foldBoundaryIntoE().decidedPParamsForEpoch(NEXT).orElseThrow();
      assertArrayEquals(
          decided,
          refolded,
          "a fresh fold that replays the boundary into E stores the same decided bytes");

      RatifyMonitor idle =
          monitor(
              new AtomicReference<>(bare(depositChange())), () -> pparams(OLD_MAJOR, OLD_DEPOSIT));
      idle.applyBlock(point(BOOTSTRAP + 1, 0), new byte[0]);
      assertEquals(BOOTSTRAP + 1, idle.observedTipEpoch().orElseThrow());
      assertTrue(
          idle.decidedPParamsForEpoch(NEXT).isEmpty(),
          "no sidecar and no replay of the boundary into E: E+1 is not decided");
      assertTrue(
          liveTip(idle).forkForEpoch(NEXT, new HashMap<>(), null, null, null).isEmpty(),
          "the missing freeze is unavailable, not the live tip's latest array");
    } finally {
      try (var walk = Files.walk(dir)) {
        walk.sorted(Comparator.reverseOrder())
            .forEach(
                p -> {
                  try {
                    Files.deleteIfExists(p);
                  } catch (Exception ignored) {
                    // best-effort temp cleanup
                  }
                });
      }
    }
  }

  /** Enter E-1 unvoted, then E with the votes. They enact at E+1. This is the fresh fold. */
  private static RatifyMonitor foldBoundaryIntoE() {
    AtomicReference<GovState> gov = new AtomicReference<>(bare(depositChange()));
    RatifyMonitor monitor = monitor(gov, () -> pparams(OLD_MAJOR, OLD_DEPOSIT));
    monitor.applyBlock(point(BOOTSTRAP + 1, 0), new byte[0]);
    gov.set(voted(depositChange()));
    monitor.applyBlock(point(E, 0), new byte[0]);
    return monitor;
  }

  private static long depositOf(byte[] pparams) {
    return SnapshotLoader.protocolParamsFromArray(pparams).govActionDeposit();
  }

  private static BlockValidator liveTip(RatifyMonitor monitor) {
    BlockValidator v = new BlockValidator(new HashMap<>(), govDeposit(OLD_DEPOSIT), 0, true);
    v.setEnactedProtocolMajor(() -> OLD_MAJOR);
    v.followFrozenPulser(monitor);
    return v;
  }

  private static RatifyMonitor monitor(AtomicReference<GovState> gov, Supplier<byte[]> pparams) {
    LongFunction<Inputs> inputs =
        epoch ->
            new Inputs(
                new DRepStakeDistribution(Map.of()),
                cred -> false,
                List.of(),
                0L,
                committee(),
                id -> 1_000_000L,
                GovernanceEnactment.UNBOUNDED_TREASURY);
    return new RatifyMonitor(
        EPOCHS,
        BOOTSTRAP,
        GovRelation.ROOT,
        gov::get,
        () -> delegated(),
        cred -> cred.equals(staker()) ? 100L : 0L,
        () -> Map.of(pool(), 100L),
        pparams,
        inputs);
  }

  private static GovAction depositChange() {
    byte[] update =
        new CborWriter().writeMapHeader(1).writeUInt(30).writeUInt(NEW_DEPOSIT).toByteArray();
    return new GovAction.ParameterChange(Optional.empty(), update, Optional.empty());
  }

  private static GovAction inEpochHardFork() {
    return new GovAction.HardForkInitiation(
        Optional.empty(), new ProtocolVersion(IN_EPOCH_MAJOR, 0));
  }

  private static GovState bare(GovAction action) {
    return GovState.seeded(Map.of(proposalId(), procedure(action)), Map.of());
  }

  private static GovState voted(GovAction action) {
    Map<Voter, Vote> votes = new LinkedHashMap<>();
    votes.put(new Voter(Role.CC_HOT_KEY, hot().hash()), Vote.YES);
    votes.put(new Voter(Role.DREP_KEY, drep().hash()), Vote.YES);
    votes.put(new Voter(Role.POOL_KEY, pool().hash()), Vote.YES);
    return GovState.seeded(Map.of(proposalId(), procedure(action)), Map.of(proposalId(), votes));
  }

  private static ProposalProcedure procedure(GovAction action) {
    return new ProposalProcedure(0, new byte[0], action);
  }

  private static GovActionId proposalId() {
    byte[] tx = new byte[32];
    tx[0] = 7;
    return new GovActionId(tx, 0);
  }

  /** A tx whose only sensitive check is the proposal deposit. in = out + deposit. */
  private static ConwayBlockBody proposalPaying(long deposit) {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    Governance.ProposalProcedure proposal =
        new Governance.ProposalProcedure(
            deposit, filled(29, 0xE0), new Governance.GovAction.InfoAction());
    Transaction tx =
        new Transaction(
            Blake2b.hash256(new byte[] {7}),
            List.of(spent),
            List.of(
                new Transaction.Output(
                    filled(29, 0x60), Transaction.Value.ada(1_000_000 - deposit))),
            0,
            0,
            0,
            com.zw3rk.bean.ledger.conway.Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(),
            true,
            new Governance.TxGovernance(List.of(proposal), Map.of()));
    return new ConwayBlockBody(
        List.of(
            new ConwayBlockBody.BlockTransaction(
                tx, filled(10, 0), new WitnessSet(List.of()), filled(10, 0), null, true)));
  }

  private static Map<Transaction.Input, UtxoEntry> utxoFor(ConwayBlockBody body) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(body.transactions().get(0).tx().inputs().get(0), UtxoEntry.ofCoin(1_000_000));
    return utxo;
  }

  private static ProtocolParams govDeposit(long deposit) {
    return new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, deposit);
  }

  private static CommitteeState committee() {
    return new CommitteeState(
        List.of(new CommitteeMember(Optional.of(hot()), true)), Ratio.of(1, 2), true, true);
  }

  private static VoteDelegationState delegated() {
    return VoteDelegationState.restore(
        Map.of(staker(), new DRep.Credentialed(drep())), Set.of(drep()));
  }

  private static LedgerPoint point(long epoch, int slotOffset) {
    byte[] hash = new byte[32];
    hash[0] = 2;
    hash[1] = (byte) slotOffset;
    return new LedgerPoint(slot(epoch) + slotOffset, hash);
  }

  private static long slot(long epoch) {
    return EPOCHS.shelleyFirstSlot()
        + (epoch - EPOCHS.shelleyFirstEpoch()) * EPOCHS.shelleyEpochLength();
  }

  private static Credential hot() {
    return key((byte) 2);
  }

  private static Credential drep() {
    return key((byte) 3);
  }

  private static Credential pool() {
    return key((byte) 4);
  }

  private static Credential staker() {
    return key((byte) 5);
  }

  private static Credential key(byte b) {
    byte[] hash = new byte[28];
    Arrays.fill(hash, b);
    return Credential.keyHash(hash);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * Conway PParams, 31 fields. Idx 12 is the protocol version, 22/23 are 1/2 voting thresholds, 27
   * is {@code govActionDeposit}. The structured fields are shaped so {@link
   * SnapshotLoader#protocolParamsFromArray} can read the enacted array back.
   */
  private static byte[] pparams(int major, long deposit) {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    w.writeUInt(0); // 0 minFeeA
    w.writeUInt(0); // 1 minFeeB
    w.writeUInt(0); // 2 maxBlockBodySize
    w.writeUInt(16_384); // 3 maxTxSize: a governed 0 binds (T25; upstream MaxTxSizeUTxO)
    w.writeUInt(0); // 4 maxBlockHeaderSize
    w.writeUInt(0); // 5 keyDeposit
    w.writeUInt(0); // 6 poolDeposit
    w.writeUInt(0); // 7 eMax
    w.writeUInt(0); // 8 nOpt
    rational(w); // 9 a0
    rational(w); // 10 rho
    rational(w); // 11 tau
    w.writeArrayHeader(2).writeUInt(major).writeUInt(0); // 12 protocolVersion
    w.writeUInt(0); // 13 minPoolCost
    w.writeUInt(0); // 14 coinsPerUTxOByte
    w.writeMapHeader(0); // 15 costModels
    w.writeArrayHeader(2); // 16 prices
    rational(w);
    rational(w);
    w.writeArrayHeader(2).writeUInt(0).writeUInt(0); // 17 maxTxExUnits
    w.writeArrayHeader(2).writeUInt(0).writeUInt(0); // 18 maxBlockExUnits
    w.writeUInt(0); // 19 maxValSize
    w.writeUInt(0); // 20 collateralPercentage
    w.writeUInt(0); // 21 maxCollateralInputs
    thresholds(w, 5); // 22 poolVotingThresholds
    thresholds(w, 10); // 23 dRepVotingThresholds
    w.writeUInt(0); // 24 committeeMinSize
    w.writeUInt(0); // 25 committeeMaxTermLength
    w.writeUInt(0); // 26 govActionLifetime
    w.writeUInt(deposit); // 27 govActionDeposit
    w.writeUInt(0); // 28 dRepDeposit
    w.writeUInt(0); // 29 dRepActivity
    rational(w); // 30 minFeeRefScriptCostPerByte
    return w.toByteArray();
  }

  private static void thresholds(CborWriter w, int n) {
    w.writeArrayHeader(n);
    for (int i = 0; i < n; i++) {
      rational(w);
    }
  }

  private static void rational(CborWriter w) {
    w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(2);
  }
}
