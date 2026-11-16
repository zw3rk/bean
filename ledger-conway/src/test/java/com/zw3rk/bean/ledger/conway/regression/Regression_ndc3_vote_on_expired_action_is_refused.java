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
package com.zw3rk.bean.ledger.conway.regression;

import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.admissionValidator;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.blockValidator;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.filled;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.id;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.inBlock;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.input;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.noWits;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.voting;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxAdmissionSeam;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * NDC-3 (vectors 00225-00241): a vote cast after the voted action's last epoch is refused with
 * {@code VotingOnExpiredGovAction} (GOV Sum 9).
 *
 * <p>cardano-ledger {@code a8202cd7f3}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:356-362}: {@code
 * checkVotesAreNotForExpiredActions curEpoch} allows a vote while {@code curEpoch <=
 * gasExpiresAfter}, run at {@code :607} on the votes that passed {@code VotersDoNotExist} and
 * {@code GovActionsDoNotExist}; the relays' {@code cardano-ledger-conway-1.22.1.0} has the same
 * test at {@code :367-373}, run at {@code :619}. The action's own proposals are in the map the
 * votes resolve against ({@code curGovActionIds = proposalsActionsMap proposals}), so a vote on a
 * proposal of the same transaction is never expired.
 *
 * <p>Bean tracked {@code GovStateChecks.votesOnExpiredActions} and called it nowhere, so such a
 * vote was admitted, packed and diffused. It now binds at admission (the validator armed for the
 * registration rules) and is counted on the block path as {@link MonitoredRule#GOV_VOTE_EXPIRY}.
 */
final class Regression_ndc3_vote_on_expired_action_is_refused {

  private static final byte[] TABLED_TX = id(0x70);
  private static final Governance.GovActionId ACTION = new Governance.GovActionId(TABLED_TX, 0);
  private static final Governance.Voter DREP =
      new Governance.Voter(Governance.Role.DREP_KEY, filled(28, 0x44));
  private static final Governance.Voter POOL =
      new Governance.Voter(Governance.Role.POOL_KEY, filled(28, 0x55));

  /** Epoch 1 at slot 150, epoch 2 at slot 250 (100 slots to an epoch). */
  private static final long EPOCH_ONE = 150;

  private static final long EPOCH_TWO = 250;

  /** An info action tabled in epoch 0 that stays votable through {@code expiresAfter}. */
  private static GovState govWithExpiry(long expiresAfter) {
    Governance.ProposalProcedure info =
        new Governance.ProposalProcedure(
            0, NdcGovFixtures.account(0x60), new Governance.GovAction.InfoAction());
    return GovState.restore(
        Map.of(ACTION, info),
        Map.of(),
        Map.of(ACTION, new GovState.ProposalMeta(0, expiresAfter, new byte[0])));
  }

  private static LedgerValidator admission(GovState gov, long slot) {
    LedgerValidator v = admissionValidator(input(1));
    v.setGovState(gov);
    v.setAdmissionSlotSource(() -> slot);
    return v;
  }

  // ---- (-) ---------------------------------------------------------------------------------

  /** (-) A vote in the epoch after the last one is refused, naming the voter and the action. */
  @Test
  void aVoteOneEpochPastTheLastIsRefusedAtAdmission() {
    LedgerValidator v = admission(govWithExpiry(1), EPOCH_TWO);
    Transaction vote = voting(1, input(1), DREP, ACTION);

    ValidationException refused =
        assertThrows(ValidationException.class, () -> v.applyTransaction(vote, noWits()));

    ConwayApplyTxErr.VotingOnExpiredActions err =
        assertInstanceOf(
            ConwayApplyTxErr.VotingOnExpiredActions.class, refused.structuredError().orElseThrow());
    assertEquals(1, err.votes().size());
    assertEquals(2, err.votes().get(0).voter().tag(), "DRep key voter");
    assertArrayEquals(DREP.hash(), err.votes().get(0).voter().hash());
    assertArrayEquals(TABLED_TX, err.votes().get(0).proposal().txId());
    assertEquals(0, err.votes().get(0).proposal().index());
    assertTrue(refused.getMessage().contains("VotingOnExpiredGovAction"), refused.getMessage());
  }

  /** (-) Every role's vote on the expired action is refused, listed as upstream's Voter order. */
  @Test
  void everyVoterRoleIsRefusedAndListedInUpstreamsVoterOrder() {
    LedgerValidator v = admission(govWithExpiry(1), EPOCH_TWO);
    Transaction both =
        NdcGovFixtures.tx(
            2,
            input(1),
            Certificates.NONE,
            new Governance.TxGovernance(
                List.of(),
                Map.of(
                    POOL,
                    Map.of(ACTION, Governance.Vote.NO),
                    DREP,
                    Map.of(ACTION, Governance.Vote.ABSTAIN))));

    ValidationException refused =
        assertThrows(ValidationException.class, () -> v.applyTransaction(both, noWits()));

    ConwayApplyTxErr.VotingOnExpiredActions err =
        (ConwayApplyTxErr.VotingOnExpiredActions) refused.structuredError().orElseThrow();
    assertEquals(2, err.votes().size());
    assertEquals(2, err.votes().get(0).voter().tag(), "committee, then DReps");
    assertEquals(4, err.votes().get(1).voter().tag(), "then stake pools");
  }

  /** (-) The mempool wires its own clock: the same vote is refused once its epoch has passed. */
  @Test
  void theMempoolJudgesAtItsOwnSlot() {
    Mempool late = NdcGovFixtures.mempool(input(3));
    late.setGovStateSource(() -> govWithExpiry(1));
    late.setCurrentSlot(EPOCH_TWO);
    assertFalse(late.add(NdcGovFixtures.held(voting(3, input(3), DREP, ACTION))));

    Mempool onTime = NdcGovFixtures.mempool(input(4));
    onTime.setGovStateSource(() -> govWithExpiry(1));
    onTime.setCurrentSlot(EPOCH_ONE);
    assertTrue(onTime.add(NdcGovFixtures.held(voting(4, input(4), DREP, ACTION))));
  }

  /**
   * (-) A transaction with both defects is named as the stock node names it: a stake pool voting on
   * an expired constitution action fails {@code checkVotesAreNotForExpiredActions} ({@code
   * Gov.hs:607}) before {@code checkVotersAreValid} ({@code :608}), so the structured error is
   * {@code VotingOnExpiredGovAction}, not {@code DisallowedVoters}. The verdict is the same.
   */
  @Test
  void expiryIsNamedBeforeDisallowedVotersWhenAPoolVotesOnAnExpiredConstitution() {
    Governance.ProposalProcedure constitution =
        new Governance.ProposalProcedure(
            0,
            NdcGovFixtures.account(0x60),
            new Governance.GovAction.NewConstitution(java.util.Optional.empty()));
    GovState gov =
        GovState.restore(
            Map.of(ACTION, constitution),
            Map.of(),
            Map.of(ACTION, new GovState.ProposalMeta(0, 1, new byte[0])));
    LedgerValidator v = admission(gov, EPOCH_TWO);

    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> v.applyTransaction(voting(1, input(1), POOL, ACTION), noWits()));

    ConwayApplyTxErr.VotingOnExpiredActions err =
        assertInstanceOf(
            ConwayApplyTxErr.VotingOnExpiredActions.class, refused.structuredError().orElseThrow());
    assertEquals(4, err.votes().get(0).voter().tag(), "the stake pool");
  }

  /**
   * (+) The same pool vote on the same action in its last epoch is refused as {@code
   * DisallowedVoters} alone: the role matrix still binds after expiry passes.
   */
  @Test
  void aPoolVoteOnAConstitutionInTheLastEpochIsStillADisallowedVoter() {
    Governance.ProposalProcedure constitution =
        new Governance.ProposalProcedure(
            0,
            NdcGovFixtures.account(0x60),
            new Governance.GovAction.NewConstitution(java.util.Optional.empty()));
    GovState gov =
        GovState.restore(
            Map.of(ACTION, constitution),
            Map.of(),
            Map.of(ACTION, new GovState.ProposalMeta(0, 1, new byte[0])));
    LedgerValidator v = admission(gov, EPOCH_ONE);

    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> v.applyTransaction(voting(1, input(1), POOL, ACTION), noWits()));

    assertInstanceOf(
        ConwayApplyTxErr.DisallowedVoters.class, refused.structuredError().orElseThrow());
  }

  // ---- (+) ---------------------------------------------------------------------------------

  /** (+) The last epoch of an action is still votable (curEpoch <= gasExpiresAfter). */
  @Test
  void aVoteInTheLastEpochIsAccepted() {
    LedgerValidator v = admission(govWithExpiry(1), EPOCH_ONE);
    assertDoesNotThrow(() -> v.applyTransaction(voting(1, input(1), DREP, ACTION), noWits()));
    assertEquals(1, v.monitoredJudged(MonitoredRule.GOV_VOTE_EXPIRY), "the epochs were compared");
  }

  /** (+) A proposal of the voting transaction itself is never expired. */
  @Test
  void aVoteOnTheTransactionsOwnProposalIsAccepted() {
    LedgerValidator v = admission(GovState.EMPTY, EPOCH_TWO);
    byte[] txId = id(5);
    Transaction.Input in = input(1);
    Governance.ProposalProcedure own =
        NdcGovFixtures.proposal(
            NdcGovFixtures.account(0x60), new Governance.GovAction.InfoAction());
    Transaction proposeAndVote =
        new Transaction(
            txId,
            List.of(in),
            List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.noCredential(), Transaction.Value.ada(1_000))),
            0,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            com.zw3rk.bean.ledger.conway.MultiAsset.EMPTY,
            List.of(),
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(),
            true,
            new Governance.TxGovernance(
                List.of(own),
                Map.of(DREP, Map.of(new Governance.GovActionId(txId, 0), Governance.Vote.YES))));

    assertDoesNotThrow(() -> v.applyTransaction(proposeAndVote, noWits()));
    assertEquals(0, v.monitoredJudged(MonitoredRule.GOV_VOTE_EXPIRY), "nothing to compare");
  }

  /** (+) An action bean holds no expiry for is not judged, and says so by not counting. */
  @Test
  void anActionWithoutRecordedExpiryIsNotJudged() {
    GovState seeded =
        GovState.seeded(
            Map.of(
                ACTION,
                new Governance.ProposalProcedure(
                    0, NdcGovFixtures.account(0x60), new Governance.GovAction.InfoAction())),
            Map.of());
    LedgerValidator v = admission(seeded, EPOCH_TWO);

    assertDoesNotThrow(() -> v.applyTransaction(voting(1, input(1), DREP, ACTION), noWits()));
    assertEquals(0, v.monitoredJudged(MonitoredRule.GOV_VOTE_EXPIRY));
  }

  /** (+) Without a slot there is no epoch: nothing is guessed. */
  @Test
  void aValidatorWithNoAdmissionSlotDoesNotJudge() {
    LedgerValidator v = admissionValidator(input(1));
    v.setGovState(govWithExpiry(1));

    assertDoesNotThrow(() -> v.applyTransaction(voting(1, input(1), DREP, ACTION), noWits()));
    assertEquals(0, v.monitoredJudged(MonitoredRule.GOV_VOTE_EXPIRY));
  }

  /** (+) A validator that is not armed for the registration rules (chain data) does not judge. */
  @Test
  void anUnarmedValidatorDoesNotJudgeAtAdmission() {
    LedgerValidator v = blockValidator(input(1));
    v.setGovState(govWithExpiry(1));
    v.setAdmissionSlotSource(() -> EPOCH_TWO);

    assertDoesNotThrow(() -> v.applyTransaction(voting(1, input(1), DREP, ACTION), noWits()));
  }

  // ---- NDC-B6: the mempool judges at epoch(tip slot + 1), not at the wall clock ----------------

  /**
   * (+) NDC-B6. The tip is a block of epoch 1; the wall clock has crossed into epoch 2. Upstream's
   * mempool ticks to {@code succ (ledgerTipSlot st)} (ouroboros-consensus {@code
   * release-ouroboros-consensus-4.2.0.0}, {@code Mempool/Impl/Common.hs:326-338}), which is still
   * epoch 1, so a vote on an action that expires after epoch 1 is admitted. Bean judged at the wall
   * clock and refused it.
   */
  @Test
  void aVoteIsAdmittedWhileTheTickedTipSlotIsStillInTheLastEpochDespiteTheWallClock() {
    Mempool m = NdcGovFixtures.mempool(input(5));
    m.setGovStateSource(() -> govWithExpiry(1));
    m.setCurrentSlot(180); // tip in epoch 1; succ = 181, still epoch 1
    m.setWallClockSlot(() -> EPOCH_TWO + 10); // the wall clock is in epoch 2
    assertTrue(m.add(NdcGovFixtures.held(voting(5, input(5), DREP, ACTION))));
  }

  /**
   * (-) NDC-B6. The tip is the last slot of epoch 1, so {@code succ tip} opens epoch 2: the vote is
   * refused even with a wall clock that is still in epoch 1 (a lagging clock does not rescue it).
   */
  @Test
  void aVoteIsRefusedWhenTheTickedTipSlotOpensTheNextEpochDespiteTheWallClock() {
    Mempool m = NdcGovFixtures.mempool(input(6));
    m.setGovStateSource(() -> govWithExpiry(1));
    m.setCurrentSlot(EPOCH_TWO - 51); // slot 199: the last slot of epoch 1; succ = 200, epoch 2
    m.setWallClockSlot(() -> EPOCH_ONE); // the wall clock lags in epoch 1
    assertFalse(m.add(NdcGovFixtures.held(voting(6, input(6), DREP, ACTION))));
  }

  /** (+) Before any tip is known there is no slot: expiry is unjudged, never guessed. */
  @Test
  void aMempoolWithoutATipDoesNotJudgeExpiryEvenWithAWallClock() {
    Mempool m = NdcGovFixtures.mempool(input(7));
    m.setGovStateSource(() -> govWithExpiry(1));
    m.setWallClockSlot(() -> EPOCH_TWO + 10);
    assertTrue(m.add(NdcGovFixtures.held(voting(7, input(7), DREP, ACTION))));
  }

  /**
   * (+/-) NDC-B6, the forge side. A block forged in a KNOWN slot is judged at that slot itself
   * ({@code ForgeInKnownSlot}), not its successor: the vote survives forging the last slot of epoch
   * 1 and is dropped when the forging slot opens epoch 2.
   */
  @Test
  void theForgeSnapshotJudgesExpiryAtTheForgingSlotItself() {
    Mempool m = NdcGovFixtures.mempool(input(8));
    m.setGovStateSource(() -> govWithExpiry(1));
    m.setCurrentSlot(180);
    Mempool.Tx vote = NdcGovFixtures.held(voting(8, input(8), DREP, ACTION));
    assertTrue(m.add(vote));
    ProtocolParams params = new ProtocolParams(0, 0);

    java.util.List<Mempool.Tx> lastSlot = m.forgeSnapshotUnder(EPOCH_TWO - 51, params, 10);
    java.util.List<Mempool.Tx> nextEpoch = m.forgeSnapshotUnder(EPOCH_TWO - 50, params, 10);

    assertEquals(1, lastSlot.size(), "slot 199 is epoch 1: still votable");
    assertEquals(0, nextEpoch.size(), "slot 200 is epoch 2: the vote expired");
  }

  /**
   * (+/-) NDC-B6, the seam. An era admission seam (Dijkstra) is handed the validity-interval slot
   * {@code max(tip, wall clock)} for the interval and pool-retirement rules, and the expiry slot
   * separately in its {@link TxAdmissionSeam.Phase1Context}: {@code succ tip} on the chain tip, the
   * forging slot itself in a forge snapshot, negative before any tip is known.
   */
  @Test
  void theEraSeamIsHandedTheTickedTipSlotAsItsExpirySlot() {
    java.util.List<long[]> seen = new java.util.ArrayList<>(); // {slot, expiry slot}
    TxAdmissionSeam recording =
        new TxAdmissionSeam() {
          @Override
          public boolean claims(byte[] rawBody, byte[] rawWitnessSet) {
            return true;
          }

          @Override
          public boolean claims(Mempool.Tx tx) {
            return true;
          }

          @Override
          public java.util.Optional<Mempool.Tx> decode(byte[] cbor, int protocolMajor) {
            return java.util.Optional.empty();
          }

          @Override
          public Phase1Outcome validatePhase1(
              Mempool.Tx tx,
              Map<Transaction.Input, com.zw3rk.bean.ledger.conway.UtxoEntry> working,
              ProtocolParams pparams,
              int networkId,
              long slot,
              com.zw3rk.bean.ledger.conway.RewardAccountView rewardAccounts,
              com.zw3rk.bean.ledger.conway.RewardAccountView.Overlay accountsPass,
              com.zw3rk.bean.ledger.conway.CertState certStatePass,
              boolean certStateRequired,
              GovState govStatePass,
              boolean govStateRequired,
              LedgerValidator.PoolVrfKeyHashSource poolVrfKeyHashSource,
              boolean phase2Valid,
              Phase1Context context) {
            seen.add(new long[] {slot, context.admissionExpirySlot()});
            return Phase1Outcome.ok();
          }
        };
    Mempool m = NdcGovFixtures.mempool(input(9));
    m.setProtocolMajor(12);
    m.setTxAdmissionSeam(recording);
    m.setCurrentSlot(180);
    m.setWallClockSlot(() -> EPOCH_TWO + 10);
    assertTrue(m.add(NdcGovFixtures.held(voting(9, input(9), DREP, ACTION))));

    assertFalse(seen.isEmpty(), "the seam must have been consulted");
    assertEquals(EPOCH_TWO + 10, seen.get(0)[0], "validity interval: max(tip, wall clock)");
    assertEquals(181, seen.get(0)[1], "expiry: succ tip, independent of the wall clock");
  }

  // ---- the block path ----------------------------------------------------------------------

  /** (-) The block path counts the same vote as GOV_VOTE_EXPIRY and applies the transaction. */
  @Test
  void theBlockPathCountsTheVoteAndDoesNotRefuseIt() {
    LedgerValidator v = blockValidator(input(1));
    v.setGovState(govWithExpiry(1));

    v.beginBlock();
    assertDoesNotThrow(
        () -> v.applyBlockTransaction(inBlock(voting(1, input(1), DREP, ACTION)), EPOCH_TWO));

    assertEquals(1, v.monitoredDivergenceCount(MonitoredRule.GOV_VOTE_EXPIRY));
    assertEquals(1, v.monitoredJudged(MonitoredRule.GOV_VOTE_EXPIRY));
    assertTrue(
        v.monitoredDivergenceDetails(MonitoredRule.GOV_VOTE_EXPIRY).get(0).contains("expired"));
  }

  /** (-) With the rule's property on, the block is refused. */
  @Test
  void theBlockPathRefusesTheVoteOnceTheRuleIsEnforced() {
    LedgerValidator v = blockValidator(input(1));
    v.setGovState(govWithExpiry(1));
    v.setBlockEnforce(MonitoredRule.GOV_VOTE_EXPIRY, true);

    v.beginBlock();
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> v.applyBlockTransaction(inBlock(voting(1, input(1), DREP, ACTION)), EPOCH_TWO));

    assertInstanceOf(
        ConwayApplyTxErr.VotingOnExpiredActions.class, refused.structuredError().orElseThrow());
  }

  /** (+) The block path counts a comparison that passes, and nothing diverges. */
  @Test
  void theBlockPathCountsAPassingVoteAsJudgedWithoutADivergence() {
    LedgerValidator v = blockValidator(input(1));
    v.setGovState(govWithExpiry(1));

    v.beginBlock();
    v.applyBlockTransaction(inBlock(voting(1, input(1), DREP, ACTION)), EPOCH_ONE);

    assertEquals(0, v.monitoredDivergenceCount(MonitoredRule.GOV_VOTE_EXPIRY));
    assertEquals(1, v.monitoredJudged(MonitoredRule.GOV_VOTE_EXPIRY));
  }

  /** The rule has no switch of its own that is on by default. */
  @Test
  void theBlockRuleIsCountOnlyByDefault() {
    assertFalse(MonitoredRule.GOV_VOTE_EXPIRY.enforcementConfigured());
  }
}
