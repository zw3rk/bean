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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** H-05: live admission uses the exact parent plus pass-local governance state. */
final class Regression_adversarial_h05_governance_state {

  @Test
  void unknownAndDisallowedVotesAreNotForgeable() {
    Transaction.Input unknownIn = input(1);
    Transaction.Input disallowedIn = input(2);
    byte[] parentTx = id(3);
    Governance.GovActionId treasuryId = new Governance.GovActionId(parentTx, 0);
    Governance.ProposalProcedure treasury =
        new Governance.ProposalProcedure(
            0,
            filled(29, 0xE0),
            new Governance.GovAction.TreasuryWithdrawals(List.of(filled(29, 0xE0)), 1));
    GovState parent =
        GovState.EMPTY.applyTx(parentTx, new Governance.TxGovernance(List.of(treasury), Map.of()));
    Mempool mempool = mempool(parent, unknownIn, disallowedIn);

    Governance.Voter drep = new Governance.Voter(Governance.Role.DREP_KEY, filled(28, 0x11));
    Governance.GovActionId unknown = new Governance.GovActionId(id(99), 0);
    assertFalse(
        mempool.add(wrap(voteTx(4, unknownIn, drep, unknown))),
        "a vote on an unknown parent/pass-local action fails GovActionsDoNotExist");

    Governance.Voter pool = new Governance.Voter(Governance.Role.POOL_KEY, filled(28, 0x22));
    assertFalse(
        mempool.add(wrap(voteTx(5, disallowedIn, pool, treasuryId))),
        "an SPO may not vote on TreasuryWithdrawals");
  }

  @Test
  void validParentAndPassLocalVotesRemainLive() {
    Transaction.Input parentVoteIn = input(6);
    Transaction.Input proposalIn = input(7);
    Transaction.Input localVoteIn = input(8);
    byte[] parentTx = id(9);
    Governance.ProposalProcedure parentProposal = infoProposal();
    GovState parent =
        GovState.EMPTY.applyTx(
            parentTx, new Governance.TxGovernance(List.of(parentProposal), Map.of()));
    Mempool mempool = mempool(parent, parentVoteIn, proposalIn, localVoteIn);
    Governance.Voter drep = new Governance.Voter(Governance.Role.DREP_KEY, filled(28, 0x33));

    assertTrue(
        mempool.add(wrap(voteTx(10, parentVoteIn, drep, new Governance.GovActionId(parentTx, 0)))),
        "a valid vote on a parent-state action remains admissible");

    Transaction proposal = proposalTx(11, proposalIn, infoProposal());
    assertTrue(mempool.add(wrap(proposal)), "a valid proposal remains admissible");
    assertTrue(
        mempool.add(
            wrap(voteTx(12, localVoteIn, drep, new Governance.GovActionId(proposal.txId(), 0)))),
        "a later tx may vote on an action tabled earlier in the same mempool pass");
  }

  @Test
  void incrementalRevalidationDropsVoteWhenActionLeavesParentState() {
    Transaction.Input voteIn = input(13);
    byte[] proposalTxId = id(14);
    Governance.GovActionId actionId = new Governance.GovActionId(proposalTxId, 0);
    GovState initial =
        GovState.EMPTY.applyTx(
            proposalTxId,
            new Governance.TxGovernance(List.of(infoProposal()), Map.of()));
    AtomicReference<GovState> parent = new AtomicReference<>(initial);
    Mempool mempool = mempool(parent::get, voteIn);
    Governance.Voter drep = new Governance.Voter(Governance.Role.DREP_KEY, filled(28, 0x44));

    assertTrue(mempool.add(wrap(voteTx(15, voteIn, drep, actionId))));
    parent.set(GovState.EMPTY);
    mempool.revalidate();

    assertTrue(
        mempool.snapshot().isEmpty(),
        "a vote must not remain forgeable after its action is enacted, expired, or otherwise removed");
  }

  @Test
  void incrementalRevalidationKeepsVoteWhenUnrelatedGovernanceChanges() {
    Transaction.Input voteIn = input(16);
    byte[] proposalTxId = id(17);
    Governance.GovActionId actionId = new Governance.GovActionId(proposalTxId, 0);
    GovState initial =
        GovState.EMPTY.applyTx(
            proposalTxId,
            new Governance.TxGovernance(List.of(infoProposal()), Map.of()));
    AtomicReference<GovState> parent = new AtomicReference<>(initial);
    Mempool mempool = mempool(parent::get, voteIn);
    Governance.Voter drep = new Governance.Voter(Governance.Role.DREP_KEY, filled(28, 0x45));

    assertTrue(mempool.add(wrap(voteTx(18, voteIn, drep, actionId))));
    parent.set(
        initial.applyTx(
            id(19), new Governance.TxGovernance(List.of(infoProposal()), Map.of())));
    mempool.revalidate();

    assertTrue(mempool.snapshot().size() == 1, "an unrelated proposal preserves valid-vote liveness");
  }

  @Test
  void forgeSubsetRechecksPassLocalGovernanceActions() {
    Transaction.Input proposalIn = input(20);
    Transaction.Input voteIn = input(21);
    Mempool mempool = mempool(() -> GovState.EMPTY, proposalIn, voteIn);
    Transaction proposal = proposalTx(22, proposalIn, infoProposal());
    Governance.Voter drep = new Governance.Voter(Governance.Role.DREP_KEY, filled(28, 0x46));
    Mempool.Tx proposalTx = wrap(proposal);
    Mempool.Tx voteTx =
        wrap(voteTx(23, voteIn, drep, new Governance.GovActionId(proposal.txId(), 0)));

    assertTrue(mempool.add(proposalTx));
    assertTrue(mempool.add(voteTx));
    List<Mempool.Tx> held = mempool.snapshot();

    assertTrue(
        Mempool.retainForgeable(held, List.of(voteTx), null, mempool.forgeValidationState())
            .isEmpty(),
        "a vote cannot be signed when packing omitted the transaction that tabled its action");
    assertTrue(
        Mempool.retainForgeable(held, held, null, mempool.forgeValidationState()).size() == 2,
        "the complete proposal/vote sequence remains forgeable");
  }

  private static Mempool mempool(GovState parent, Transaction.Input... inputs) {
    return mempool(() -> parent, inputs);
  }

  private static Mempool mempool(
      java.util.function.Supplier<GovState> parent, Transaction.Input... inputs) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (Transaction.Input input : inputs) {
      tip.put(input, UtxoEntry.ofCoin(1_000));
    }
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    mempool.setGovStateSource(parent);
    mempool.requireGovState();
    return mempool;
  }

  private static Governance.ProposalProcedure infoProposal() {
    return new Governance.ProposalProcedure(
        0, filled(29, 0xE0), new Governance.GovAction.InfoAction());
  }

  private static Transaction proposalTx(
      int tag, Transaction.Input input, Governance.ProposalProcedure proposal) {
    return governanceTx(tag, input, new Governance.TxGovernance(List.of(proposal), Map.of()));
  }

  private static Transaction voteTx(
      int tag, Transaction.Input input, Governance.Voter voter, Governance.GovActionId action) {
    return governanceTx(
        tag,
        input,
        new Governance.TxGovernance(List.of(), Map.of(voter, Map.of(action, Governance.Vote.YES))));
  }

  private static Transaction governanceTx(
      int tag, Transaction.Input input, Governance.TxGovernance governance) {
    return new Transaction(
        id(tag),
        List.of(input),
        List.of(new Transaction.Output(filled(29, 0x80), Transaction.Value.ada(1_000))),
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

  private static Mempool.Tx wrap(Transaction tx) {
    return new Mempool.Tx(tx, new WitnessSet(List.of()), 100);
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
