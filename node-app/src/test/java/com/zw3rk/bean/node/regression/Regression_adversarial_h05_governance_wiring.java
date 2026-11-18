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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.TxGovernance;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.node.BlockValidator;
import com.zw3rk.bean.node.MempoolTxs;
import com.zw3rk.bean.node.StatefulValidationWiring;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Pins the H-05 production wiring step — {@link StatefulValidationWiring#wireGovernanceValidation},
 * the step the boot runs — against a real mempool, a real block validator and a real governance
 * tracker, rather than only hand-built validators.
 *
 * <p>The facts: both validators read the tracker's live governance state, both are armed, and the
 * source is wired before the arm. The last one is observable because arming re-validates what the
 * mempool holds: a vote on a proposal the tracker knows survives only if the arm can already see
 * the tracker.
 *
 * <p>G2 (owner flip, 2026-11-14): a mempool refuses a vote it cannot resolve, so the held vote is
 * admitted through an earlier source that knows the proposal and then stops answering; it survives
 * the arm's re-validation only through the tracker.
 */
final class Regression_adversarial_h05_governance_wiring {

  // A test-ring key (HC29): the vote it casts carries a real witness.
  private static final Voter DREP = new Voter(Governance.Role.DREP_KEY, MempoolTxs.keyHash(0x11));
  private static final ProtocolParams PP = new ProtocolParams(0, 0);

  @Test
  void fullNodeMainWiresAndArmsBothLiveGovernanceValidators() {
    byte[] proposer = id(1);
    GovActionId tabled = new GovActionId(proposer, 0);
    GovernanceTracker tracker =
        new GovernanceTracker(
            GovState.EMPTY.applyTx(proposer, new TxGovernance(List.of(infoProposal()), Map.of())),
            VoteDelegationState.EMPTY);
    Transaction.Input in = input(2);
    Mempool mempool = new Mempool(tip(in), PP, -1, 1 << 20);
    Transaction vote = voteTx(2, in, tabled);
    java.util.concurrent.atomic.AtomicReference<GovState> earlier =
        new java.util.concurrent.atomic.AtomicReference<>(tracker.govState());
    mempool.setGovStateSource(earlier::get);
    assertTrue(
        mempool.add(MempoolTxs.signedOf(vote)),
        "admitted against an earlier source that knows the proposal");
    earlier.set(null); // that source stops answering: only the tracker resolves the vote now
    BlockValidator validator = new BlockValidator(tip(in), PP, -1, true);

    StatefulValidationWiring.wireGovernanceValidation(mempool, validator, tracker, null);

    assertTrue(mempool.forgeValidationState().govStateRequired(), "the mempool rule is armed");
    assertTrue(validator.govStateRequired(), "the block validator rule is armed");
    assertEquals(
        1,
        mempool.snapshot().size(),
        "wired before armed: the arm's re-validation resolves the vote against the tracker");
    assertEquals(
        List.of(),
        validator.divergences(10, body(vote)),
        "the block validator reads the tracker: a vote on its proposal is valid");
    assertFalse(
        validator.divergences(10, body(voteTx(3, in, new GovActionId(id(9), 0)))).isEmpty(),
        "and armed: a vote on an action the tracker does not hold is flagged, not deferred");

    // Control: the survival check has teeth. Armed before its source, the held vote is dropped.
    Mempool armedFirst = new Mempool(tip(in), PP, -1, 1 << 20);
    java.util.concurrent.atomic.AtomicReference<GovState> before =
        new java.util.concurrent.atomic.AtomicReference<>(tracker.govState());
    armedFirst.setGovStateSource(before::get);
    assertTrue(armedFirst.add(MempoolTxs.signedOf(vote)));
    before.set(null);
    armedFirst.requireGovState();
    assertTrue(armedFirst.snapshot().isEmpty(), "armed before its source, the vote is dropped");
  }

  @Test
  void withoutABlockValidatorTheStepArmsNothing() {
    Transaction.Input in = input(4);
    Mempool mempool = new Mempool(tip(in), PP, -1, 1 << 20);

    StatefulValidationWiring.wireGovernanceValidation(mempool, null, new GovernanceTracker(), null);

    assertFalse(
        mempool.forgeValidationState().govStateRequired(),
        "the step is guarded on both validators: no block validator, no governance arming");
  }

  @Test
  void fromGenesisMempoolWiresAndArmsLiveGovernanceWithoutBlockValidator() {
    byte[] proposer = id(10);
    GovActionId tabled = new GovActionId(proposer, 0);
    GovernanceTracker tracker =
        new GovernanceTracker(
            GovState.EMPTY.applyTx(proposer, new TxGovernance(List.of(infoProposal()), Map.of())),
            VoteDelegationState.EMPTY);
    Transaction.Input in1 = input(11);
    Transaction.Input in2 = input(12);
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>(tip(in1));
    tip.put(in2, UtxoEntry.ofCoin(1_000));
    Mempool mempool = new Mempool(tip, PP, -1, 1 << 20);

    StatefulValidationWiring.wireGovernanceValidation(mempool, null, tracker, null, false, true);

    assertTrue(
        mempool.forgeValidationState().govStateRequired(),
        "from-genesis full-validation mempool is armed even when blockValidator is null");
    assertTrue(
        mempool.add(MempoolTxs.signedOf(voteTx(11, in1, tabled))),
        "a vote on an action the from-genesis tracker holds is admitted");
    assertFalse(
        mempool.add(MempoolTxs.signedOf(voteTx(12, in2, new GovActionId(id(99), 0)))),
        "a vote on an unknown action is rejected once the from-genesis mempool is armed");
  }

  private static Governance.ProposalProcedure infoProposal() {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    System.arraycopy(filled(28, 0x60), 0, rewardAccount, 1, 28);
    return new Governance.ProposalProcedure(
        0, rewardAccount, new Governance.GovAction.InfoAction());
  }

  private static Transaction voteTx(int tag, Transaction.Input input, GovActionId action) {
    return new Transaction(
        id(tag),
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
        new TxGovernance(List.of(), Map.of(DREP, Map.of(action, Vote.YES))));
  }

  private static ConwayBlockBody body(Transaction tx) {
    return new ConwayBlockBody(
        List.of(
            new ConwayBlockBody.BlockTransaction(
                tx, new byte[1], MempoolTxs.voterSignatures(tx), new byte[1], null, true)));
  }

  private static Map<Transaction.Input, UtxoEntry> tip(Transaction.Input in) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    tip.put(in, UtxoEntry.ofCoin(1_000));
    return tip;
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
