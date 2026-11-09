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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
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
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongFunction;
import org.junit.jupiter.api.Test;

/**
 * L-A4r-AHEAD for a boundary after the snapshot's. {@code
 * Regression_l_a4r_ahead_scheduled_next_epoch} covers {@code bootstrapEpoch + 1} from the
 * snapshot's {@code futurePParams}. This class does not touch that test.
 *
 * <p>A candidate block in epoch E+1, judged while the tip is still in E, must use the pparams and
 * the protocol major the frozen pulser enacts at that boundary. The pulser was frozen on entry to
 * E, so a change ratified from votes cast before E enacts at E+1 even when E+1 is not the snapshot
 * boundary. If that freeze is not stored, the fork is unavailable — never the latest known
 * parameters.
 *
 * <p>Upstream installs those parameters by ticking the anchored state across the boundary: {@code
 * solidifyNextEpochPParams} forces the thunk {@code predictFuturePParams} stored at the previous
 * boundary, and EPOCH sets {@code cgsCurPParams} to {@code nextEpochPParams}. Bean matches that
 * solidified value, not a fresh prediction from the live in-epoch state.
 */
final class Regression_l_a4r_ahead_later_boundary {

  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);

  /** Snapshot / bootstrap epoch. The snapshot schedule, which this class does not use, is 5. */
  private static final long BOOTSTRAP = 4;

  /** The tip sits in this epoch. It is not the snapshot boundary. */
  private static final long TIP_EPOCH = 6;

  /** The candidate's epoch. The change enacts here, two boundaries after the snapshot's. */
  private static final long NEXT_EPOCH = 7;

  private static final int OLD_MAJOR = 10;
  private static final int NEW_MAJOR = 11;
  private static final long OLD_DEPOSIT = 200;
  private static final long NEW_DEPOSIT = 100;

  /**
   * (−) A proposal that pays the deposit enacted at a later boundary is valid on the candidate.
   * Under the latest known deposit it is {@code ProposalDepositIncorrect}.
   */
  @Test
  void candidatePastALaterBoundaryIsValidUnderTheEnactedDeposit() {
    RatifyMonitor monitor = laterBoundary(depositChange());
    byte[] decided = monitor.decidedPParamsForEpoch(NEXT_EPOCH).orElseThrow();
    assertEquals(
        NEW_DEPOSIT,
        SnapshotLoader.protocolParamsFromArray(decided).govActionDeposit(),
        "the pulser frozen on entry to the tip epoch enacts the new deposit at the next boundary");
    assertEquals(OLD_MAJOR, Enact.protocolVersionOf(decided).major());

    BlockValidator live = liveTip(monitor);
    ConwayBlockBody body = proposalPaying(NEW_DEPOSIT);
    BlockValidator fork =
        live.forkForEpoch(NEXT_EPOCH, utxoFor(body), null, null, null).orElseThrow();

    assertEquals(
        List.of(),
        fork.divergences(slot(NEXT_EPOCH), body),
        "a block valid only under the deposit enacted at this later boundary must not be judged"
            + " under the latest known deposit");
    assertEquals(OLD_DEPOSIT, live.protocolParams().govActionDeposit(), "the live tip is unchanged");
  }

  /**
   * (−) The same later boundary's hard fork is the candidate's protocol major, not the major the
   * live tip still has.
   */
  @Test
  void candidatePastALaterBoundaryUsesTheEnactedMajor() {
    RatifyMonitor monitor = laterBoundary(hardFork());
    assertEquals(
        NEW_MAJOR,
        Enact.protocolVersionOf(monitor.decidedPParamsForEpoch(NEXT_EPOCH).orElseThrow()).major());

    BlockValidator fork =
        liveTip(monitor).forkForEpoch(NEXT_EPOCH, new HashMap<>(), null, null, null).orElseThrow();

    assertEquals(NEW_MAJOR, fork.enactedProtocolMajorOrDefault());
  }

  /**
   * (−) No freeze for that boundary: the fork is not built. Falling through to the latest known
   * parameters is the bug.
   */
  @Test
  void missingFreezeIsUnavailableRatherThanTheLatestParameters() {
    RatifyMonitor monitor = laterBoundary(depositChange());
    assertTrue(monitor.observedTipEpoch().isPresent());
    assertEquals(TIP_EPOCH, monitor.observedTipEpoch().orElseThrow());
    assertTrue(
        monitor.decidedPParamsForEpoch(NEXT_EPOCH + 1).isEmpty(),
        "two epochs ahead is not frozen yet");

    BlockValidator live = liveTip(monitor);
    assertTrue(
        live.forkForEpoch(NEXT_EPOCH + 1, new HashMap<>(), null, null, null).isEmpty(),
        "a candidate past the tip with no frozen pulser is STATE_UNAVAILABLE, not the latest"
            + " known parameters");
    assertTrue(live.protocolParamsForEpoch(NEXT_EPOCH + 1).isEmpty());
  }

  /** (+) The tip's own epoch keeps the parameters already in force. */
  @Test
  void theTipEpochKeepsTheParametersAlreadyInForce() {
    RatifyMonitor monitor = laterBoundary(depositChange());
    BlockValidator live = liveTip(monitor);
    ConwayBlockBody body = proposalPaying(NEW_DEPOSIT);
    BlockValidator fork =
        live.forkForEpoch(TIP_EPOCH, utxoFor(body), null, null, null).orElseThrow();

    List<String> divergences = fork.divergences(slot(TIP_EPOCH), body);
    assertFalse(divergences.isEmpty(), divergences.toString());
    assertTrue(
        divergences.get(0).contains("ProposalDepositIncorrect"), divergences.get(0));
    assertEquals(OLD_MAJOR, fork.enactedProtocolMajorOrDefault());
  }

  /** Enter epoch 5 with the action unvoted, then epoch 6 with the votes. They enact at 7. */
  private static RatifyMonitor laterBoundary(GovAction action) {
    AtomicReference<GovState> gov = new AtomicReference<>(bare(action));
    RatifyMonitor monitor = monitor(gov);
    monitor.applyBlock(point(BOOTSTRAP + 1), new byte[0]);
    gov.set(voted(action));
    monitor.applyBlock(point(TIP_EPOCH), new byte[0]);
    return monitor;
  }

  private static BlockValidator liveTip(RatifyMonitor monitor) {
    BlockValidator v =
        new BlockValidator(new HashMap<>(), govDeposit(OLD_DEPOSIT), 0, true);
    v.setEnactedProtocolMajor(() -> OLD_MAJOR);
    v.followFrozenPulser(monitor);
    return v;
  }

  private static RatifyMonitor monitor(AtomicReference<GovState> gov) {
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
        () -> pparams(OLD_MAJOR, OLD_DEPOSIT),
        inputs);
  }

  private static GovAction depositChange() {
    byte[] update =
        new CborWriter().writeMapHeader(1).writeUInt(30).writeUInt(NEW_DEPOSIT).toByteArray();
    return new GovAction.ParameterChange(Optional.empty(), update, Optional.empty());
  }

  private static GovAction hardFork() {
    return new GovAction.HardForkInitiation(
        Optional.empty(), new ProtocolVersion(NEW_MAJOR, 0));
  }

  private static GovState bare(GovAction action) {
    return GovState.seeded(Map.of(proposalId(), procedure(action)), Map.of());
  }

  private static GovState voted(GovAction action) {
    Map<Voter, Vote> votes = new LinkedHashMap<>();
    votes.put(new Voter(Role.CC_HOT_KEY, hot().hash()), Vote.YES);
    votes.put(new Voter(Role.DREP_KEY, drep().hash()), Vote.YES);
    votes.put(new Voter(Role.POOL_KEY, pool().hash()), Vote.YES);
    return GovState.seeded(
        Map.of(proposalId(), procedure(action)), Map.of(proposalId(), votes));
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
            List.of(new Transaction.Output(filled(29, 0x60), Transaction.Value.ada(1_000_000 - deposit))),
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

  private static LedgerPoint point(long epoch) {
    return new LedgerPoint(slot(epoch), new byte[32]);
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
