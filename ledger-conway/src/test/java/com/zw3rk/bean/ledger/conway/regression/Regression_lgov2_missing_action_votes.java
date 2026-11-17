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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.TxGovernance;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * <b>L-GOV2, the missing-action half</b> — a vote is recorded against a gov action only when that
 * action is known, and "known" includes the proposals the same transaction tables.
 *
 * <p>Upstream (cardano-ledger {@code a8202cd7f3}, {@code Conway/Rules/Gov.hs:569-613}) first folds
 * the transaction's proposals into {@code proposals} ({@code foldlM' processProposal}), then splits
 * the votes against {@code curGovActionIds = proposalsActionsMap proposals}: a vote on an id outside
 * that map fails {@code GovActionsDoNotExist}, and only the known votes are added ({@code
 * proposalsAddVote} is an {@code OMap.adjust}, a no-op for an absent id). bean diverged twice:
 *
 * <ul>
 *   <li>{@link GovState#applyAll} attached a vote table to ANY voted id, so a vote on a missing
 *       action (a block followed in monitor mode, or a gap in bean's view) left an orphan entry in
 *       the governance state that is carried in every checkpoint and never pruned — nothing
 *       removes votes of an id that was never tabled.
 *   <li>{@link LedgerValidator}'s GOV vote check resolved the voted action against the state
 *       BEFORE the transaction's own proposals were folded, so under {@code requireGovState()} a
 *       chain-valid transaction that proposes an action and votes on it in the same body was
 *       false-rejected with {@code GovActionsDoNotExist} — the follower-wedge class (#156).
 * </ul>
 */
final class Regression_lgov2_missing_action_votes {

  private static final Voter DREP =
      new Voter(Governance.Role.DREP_KEY, com.zw3rk.bean.ledger.conway.MempoolTxs.keyHash(0x11));

  /** (−) A vote on an action that is not tabled leaves no trace in the governance state. */
  @Test
  void aVoteOnAMissingActionIsNotRecorded() {
    GovActionId missing = new GovActionId(id(99), 0);
    GovState after =
        GovState.EMPTY.applyTx(
            id(1), new TxGovernance(List.of(), Map.of(DREP, Map.of(missing, Vote.YES))));

    assertTrue(after.votesFor(missing).isEmpty(), "no vote table for a missing action");
    assertFalse(
        after.votes().containsKey(missing),
        "an orphan vote entry would be carried in every checkpoint and never pruned");
  }

  /** (+) A vote on a tabled action, and on one the same transaction tables, is recorded. */
  @Test
  void votesOnKnownAndSameTransactionActionsAreRecorded() {
    byte[] parentTx = id(2);
    GovActionId parentAction = new GovActionId(parentTx, 0);
    GovState parent =
        GovState.EMPTY.applyTx(parentTx, new TxGovernance(List.of(infoProposal()), Map.of()));

    byte[] txId = id(3);
    GovActionId ownAction = new GovActionId(txId, 0);
    GovState after =
        parent.applyTx(
            txId,
            new TxGovernance(
                List.of(infoProposal()),
                Map.of(DREP, Map.of(parentAction, Vote.NO, ownAction, Vote.YES))));

    assertEquals(Vote.NO, after.votesFor(parentAction).get(DREP));
    assertEquals(
        Vote.YES,
        after.votesFor(ownAction).get(DREP),
        "upstream folds the transaction's proposals before its votes");
  }

  /** (+) In one batch, a later transaction may vote on an action an earlier one tabled. */
  @Test
  void aLaterTransactionInTheSameBlockMayVoteOnAnEarlierOnesAction() {
    byte[] proposer = id(4);
    GovActionId action = new GovActionId(proposer, 0);
    GovState after =
        GovState.EMPTY.applyAll(
            List.of(
                new GovState.TxGov(proposer, new TxGovernance(List.of(infoProposal()), Map.of())),
                new GovState.TxGov(
                    id(5), new TxGovernance(List.of(), Map.of(DREP, Map.of(action, Vote.YES))))));
    assertEquals(Vote.YES, after.votesFor(action).get(DREP));
  }

  /** (−) Proposing and voting in one transaction must not fail GovActionsDoNotExist. */
  @Test
  void aTransactionMayVoteOnTheActionItTables() {
    Transaction.Input in = input(6);
    LedgerValidator validator = validator(in);
    Transaction tx =
        governanceTx(6, in, List.of(infoProposal()), txId -> new GovActionId(txId, 0));

    validator.applyTransaction(
        tx, com.zw3rk.bean.ledger.conway.MempoolTxs.voterSignatures(tx)); // must not throw
    assertEquals(
        Vote.YES,
        validatorState(tx).votesFor(new GovActionId(tx.txId(), 0)).get(DREP),
        "the same-tx vote is recorded against the action the tx tabled");
  }

  /** (+) A vote on an action neither the parent state nor the transaction tables still fails. */
  @Test
  void aVoteOnAnUnknownActionIsStillRejected() {
    Transaction.Input in = input(7);
    LedgerValidator validator = validator(in);
    // Tables index 0 but votes on index 1, which does not exist.
    Transaction tx =
        governanceTx(7, in, List.of(infoProposal()), txId -> new GovActionId(txId, 1));

    ValidationException rejected =
        assertThrows(ValidationException.class, () -> validator.applyTransaction(tx, noWits()));
    assertTrue(rejected.getMessage().contains("GovActionsDoNotExist"), rejected.getMessage());
  }

  // ---- fixture ---------------------------------------------------------------------------------

  private static GovState validatorState(Transaction tx) {
    return GovState.EMPTY.applyTx(tx.txId(), tx.governance());
  }

  private static LedgerValidator validator(Transaction.Input in) {
    LedgerValidator v =
        new LedgerValidator(
            new HashMap<>(Map.of(in, UtxoEntry.ofCoin(1_000))), new ProtocolParams(0, 0));
    v.setGovState(GovState.EMPTY);
    v.requireGovState();
    return v;
  }

  private static Governance.ProposalProcedure infoProposal() {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    System.arraycopy(filled(28, 0x60), 0, rewardAccount, 1, 28);
    return new Governance.ProposalProcedure(
        0, rewardAccount, new Governance.GovAction.InfoAction());
  }

  private static Transaction governanceTx(
      int tag,
      Transaction.Input input,
      List<Governance.ProposalProcedure> proposals,
      java.util.function.Function<byte[], GovActionId> votedAction) {
    byte[] txId = id(tag);
    TxGovernance governance =
        new TxGovernance(proposals, Map.of(DREP, Map.of(votedAction.apply(txId), Vote.YES)));
    return new Transaction(
        txId,
        List.of(input),
        List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.noCredential(), Transaction.Value.ada(1_000))),
        0,
        0,
        0,
        Certificates.NONE,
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
        governance);
  }

  private static WitnessSet noWits() {
    return new WitnessSet(List.of());
  }

  private static Transaction.Input input(int tag) {
    return new Transaction.Input(filled(32, tag), 0);
  }

  private static byte[] id(int tag) {
    return Blake2b.hash256(new byte[] {(byte) tag});
  }

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }
}
