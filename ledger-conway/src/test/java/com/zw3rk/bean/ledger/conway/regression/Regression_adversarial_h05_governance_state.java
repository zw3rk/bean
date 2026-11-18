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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** H-05: live admission uses the exact parent plus pass-local governance state. */
final class Regression_adversarial_h05_governance_state {

  /**
   * Pinned source proof: cardano-ledger@9edd1c6, Conway Rules/Ledger.hs runs CERTS before GOV and
   * passes certStateAfterCERTS to Rules/Gov.hs's ProposalReturnAccountDoesNotExist check.
   */
  @Test
  void proposalReturnAccountUsesPostCertificatesStateInTheSameTransaction() {
    Credential account = Credential.keyHash(MempoolTxs.keyHash(0x51));
    Transaction.Input registerIn = input(50);
    Transaction.Input deregisterIn = input(51);
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    tip.put(registerIn, UtxoEntry.ofCoin(1_000));
    tip.put(deregisterIn, UtxoEntry.ofCoin(1_000));

    LedgerValidator registering = new LedgerValidator(new HashMap<>(tip), new ProtocolParams(0, 0));
    registering.setCertState(CertState.EMPTY);
    registering.requireCertState();
    assertTrue(
        applies(registering, proposalWithCertificate(52, registerIn, account, true)),
        "CERTS runs before GOV: a same-tx registration makes the return account exist");

    LedgerValidator deregistering =
        new LedgerValidator(new HashMap<>(tip), new ProtocolParams(0, 0));
    deregistering.setCertState(CertState.EMPTY.registerStakeKey(account, 0));
    deregistering.requireCertState();
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () ->
                deregistering.applyTransaction(
                    proposalWithCertificate(53, deregisterIn, account, false), noWits()));
    assertTrue(rejected.getMessage().contains("ProposalReturnAccountDoesNotExist"));
  }

  @Test
  void missingCertificateStateFailsClosedForProposal() {
    Credential account = Credential.keyHash(MempoolTxs.keyHash(0x50));
    Transaction.Input proposalIn = input(49);
    LedgerValidator validator =
        new LedgerValidator(
            new HashMap<>(Map.of(proposalIn, UtxoEntry.ofCoin(1_000))), new ProtocolParams(0, 0));
    validator.requireCertState();

    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () ->
                validator.applyTransaction(
                    proposalTx(49, proposalIn, infoProposal(account)), noWits()));
    assertTrue(rejected.getMessage().contains("ProposalReturnAccountDoesNotExist"));
  }

  @Test
  void earlierRegistrationMakesALaterProposalLiveButAnEarlierDeregistrationDoesNot() {
    Credential account = Credential.keyHash(MempoolTxs.keyHash(0x52));
    Transaction.Input firstIn = input(54);
    Transaction.Input proposalIn = input(55);
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    tip.put(firstIn, UtxoEntry.ofCoin(1_000));
    tip.put(proposalIn, UtxoEntry.ofCoin(1_000));

    LedgerValidator registeredSequence =
        new LedgerValidator(new HashMap<>(tip), new ProtocolParams(0, 0));
    registeredSequence.setCertState(CertState.EMPTY);
    registeredSequence.requireCertState();
    registeredSequence.applyTransaction(certificateTx(56, firstIn, account, true), noWits());
    assertTrue(
        applies(registeredSequence, proposalTx(57, proposalIn, infoProposal(account))),
        "a proposal sees a registration accepted earlier in the pass");

    LedgerValidator deregisteredSequence =
        new LedgerValidator(new HashMap<>(tip), new ProtocolParams(0, 0));
    deregisteredSequence.setCertState(CertState.EMPTY.registerStakeKey(account, 0));
    deregisteredSequence.requireCertState();
    deregisteredSequence.applyTransaction(certificateTx(58, firstIn, account, false), noWits());
    assertThrows(
        ValidationException.class,
        () ->
            deregisteredSequence.applyTransaction(
                proposalTx(59, proposalIn, infoProposal(account)), noWits()),
        "a proposal sees a deregistration accepted earlier in the pass");
  }

  @Test
  void mempoolUsesOneTargetedParentProjectionAndSequencesCertificateEffects() {
    Credential account = Credential.keyHash(MempoolTxs.keyHash(0x53));
    Transaction.Input registrationIn = input(60);
    Transaction.Input proposalIn = input(61);
    AtomicReference<Set<Credential>> requested = new AtomicReference<>();
    Mempool mempool =
        certMempool(
            (credentials, pools) -> {
              requested.set(Set.copyOf(credentials));
              return CertState.EMPTY;
            },
            registrationIn,
            proposalIn);

    assertTrue(mempool.add(wrap(certificateTx(62, registrationIn, account, true))));
    assertTrue(
        mempool.add(wrap(proposalTx(63, proposalIn, infoProposal(account)))),
        "a later admission replays the held registration before judging the proposal");
    assertTrue(
        requested.get().contains(account),
        "the atomic parent projection must explicitly request the return-account credential");
  }

  @Test
  void mempoolRejectsUnknownAndEarlierDeregisteredReturnAccounts() {
    Credential unknown = Credential.keyHash(MempoolTxs.keyHash(0x54));
    Transaction.Input unknownIn = input(64);
    Mempool emptyParent = certMempool((credentials, pools) -> CertState.EMPTY, unknownIn);
    assertFalse(emptyParent.add(wrap(proposalTx(65, unknownIn, infoProposal(unknown)))));

    Credential registered = Credential.keyHash(MempoolTxs.keyHash(0x55));
    Transaction.Input deregistrationIn = input(66);
    Transaction.Input proposalIn = input(67);
    CertState parent = CertState.EMPTY.registerStakeKey(registered, 0);
    Mempool deregistered =
        certMempool((credentials, pools) -> parent, deregistrationIn, proposalIn);
    assertTrue(deregistered.add(wrap(certificateTx(68, deregistrationIn, registered, false))));
    assertFalse(
        deregistered.add(wrap(proposalTx(69, proposalIn, infoProposal(registered)))),
        "a held deregistration must be replayed before a later proposal is judged");
  }

  @Test
  void liveParentChangeDropsAProposalWhoseReturnAccountWasDeregistered() {
    Credential account = Credential.keyHash(MempoolTxs.keyHash(0x56));
    Transaction.Input proposalIn = input(70);
    AtomicReference<CertState> parent =
        new AtomicReference<>(CertState.EMPTY.registerStakeKey(account, 0));
    Mempool mempool = certMempool((credentials, pools) -> parent.get(), proposalIn);

    assertTrue(mempool.add(wrap(proposalTx(71, proposalIn, infoProposal(account)))));
    parent.set(CertState.EMPTY);
    mempool.revalidate();

    assertTrue(
        mempool.snapshot().isEmpty(),
        "incremental/live-follow revalidation must drop a now-unregistered return account");
  }

  @Test
  void forgeSubsetRechecksRegistrationProposalDependency() {
    Credential account = Credential.keyHash(MempoolTxs.keyHash(0x57));
    Transaction.Input registrationIn = input(72);
    Transaction.Input proposalIn = input(73);
    Mempool mempool =
        certMempool((credentials, pools) -> CertState.EMPTY, registrationIn, proposalIn);
    Mempool.Tx registration = wrap(certificateTx(74, registrationIn, account, true));
    Mempool.Tx proposal = wrap(proposalTx(75, proposalIn, infoProposal(account)));

    assertTrue(mempool.add(registration));
    assertTrue(mempool.add(proposal));
    List<Mempool.Tx> held = mempool.snapshot();

    // The forge hands the re-check the mempool's own reward accounts, as ProducerWiring does.
    RewardAccountView accounts = mempool.rewardAccountsView();
    assertTrue(
        Mempool.retainForgeable(held, List.of(proposal), accounts, mempool.forgeValidationState())
            .isEmpty(),
        "a packed proposal cannot inherit a registration omitted from the body");
    assertTrue(
        Mempool.retainForgeable(held, held, accounts, mempool.forgeValidationState()).size() == 2,
        "the complete registration/proposal sequence remains forgeable");
  }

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

    Governance.Voter drep =
        new Governance.Voter(Governance.Role.DREP_KEY, MempoolTxs.keyHash(0x11));
    Governance.GovActionId unknown = new Governance.GovActionId(id(99), 0);
    assertFalse(
        mempool.add(wrap(voteTx(4, unknownIn, drep, unknown))),
        "a vote on an unknown parent/pass-local action fails GovActionsDoNotExist");

    Governance.Voter pool =
        new Governance.Voter(Governance.Role.POOL_KEY, MempoolTxs.keyHash(0x22));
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
    Governance.Voter drep =
        new Governance.Voter(Governance.Role.DREP_KEY, MempoolTxs.keyHash(0x33));

    assertTrue(
        mempool.add(wrap(voteTx(10, parentVoteIn, drep, new Governance.GovActionId(parentTx, 0)))),
        "a valid vote on a parent-state action remains admissible");

    Transaction proposal = proposalTx(11, proposalIn, infoProposal());
    assertTrue(mempool.add(wrap(proposal)), "a valid proposal remains admissible");
    assertTrue(
        mempool.add(
            wrap(
                voteTx(
                    12,
                    localVoteIn,
                    drep,
                    new Governance.GovActionId(MempoolTxs.txId(proposal), 0)))),
        "a later tx may vote on an action tabled earlier in the same mempool pass");
  }

  @Test
  void incrementalRevalidationDropsVoteWhenActionLeavesParentState() {
    Transaction.Input voteIn = input(13);
    byte[] proposalTxId = id(14);
    Governance.GovActionId actionId = new Governance.GovActionId(proposalTxId, 0);
    GovState initial =
        GovState.EMPTY.applyTx(
            proposalTxId, new Governance.TxGovernance(List.of(infoProposal()), Map.of()));
    AtomicReference<GovState> parent = new AtomicReference<>(initial);
    Mempool mempool = mempool(parent::get, voteIn);
    Governance.Voter drep =
        new Governance.Voter(Governance.Role.DREP_KEY, MempoolTxs.keyHash(0x44));

    assertTrue(mempool.add(wrap(voteTx(15, voteIn, drep, actionId))));
    parent.set(GovState.EMPTY);
    mempool.revalidate();

    assertTrue(
        mempool.snapshot().isEmpty(),
        "a vote must not remain forgeable after its action is enacted, expired, or otherwise"
            + " removed");
  }

  @Test
  void incrementalRevalidationKeepsVoteWhenUnrelatedGovernanceChanges() {
    Transaction.Input voteIn = input(16);
    byte[] proposalTxId = id(17);
    Governance.GovActionId actionId = new Governance.GovActionId(proposalTxId, 0);
    GovState initial =
        GovState.EMPTY.applyTx(
            proposalTxId, new Governance.TxGovernance(List.of(infoProposal()), Map.of()));
    AtomicReference<GovState> parent = new AtomicReference<>(initial);
    Mempool mempool = mempool(parent::get, voteIn);
    Governance.Voter drep =
        new Governance.Voter(Governance.Role.DREP_KEY, MempoolTxs.keyHash(0x45));

    assertTrue(mempool.add(wrap(voteTx(18, voteIn, drep, actionId))));
    parent.set(
        initial.applyTx(id(19), new Governance.TxGovernance(List.of(infoProposal()), Map.of())));
    mempool.revalidate();

    assertTrue(
        mempool.snapshot().size() == 1, "an unrelated proposal preserves valid-vote liveness");
  }

  @Test
  void forgeSubsetRechecksPassLocalGovernanceActions() {
    Transaction.Input proposalIn = input(20);
    Transaction.Input voteIn = input(21);
    Mempool mempool = mempool(() -> GovState.EMPTY, proposalIn, voteIn);
    Transaction proposal = proposalTx(22, proposalIn, infoProposal());
    Governance.Voter drep =
        new Governance.Voter(Governance.Role.DREP_KEY, MempoolTxs.keyHash(0x46));
    Mempool.Tx proposalTx = wrap(proposal);
    Mempool.Tx voteTx =
        wrap(voteTx(23, voteIn, drep, new Governance.GovActionId(MempoolTxs.txId(proposal), 0)));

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

  private static Mempool certMempool(
      com.zw3rk.bean.ledger.conway.CertStateSource source, Transaction.Input... inputs) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (Transaction.Input input : inputs) {
      tip.put(input, UtxoEntry.ofCoin(1_000));
    }
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    mempool.setCertStateSource(source);
    // The node wires the reward accounts with the certificate source, from the same ledger state.
    mempool.setRewardAccounts(accountsOf(source));
    mempool.requireCertState();
    return mempool;
  }

  /** The stake credentials {@code source} holds as registered, read as empty reward accounts. */
  private static RewardAccountView accountsOf(
      com.zw3rk.bean.ledger.conway.CertStateSource source) {
    return new RewardAccountView() {
      @Override
      public Accounts lookup(Collection<Credential> credentials) {
        CertState tip = source.snapshot(credentials, Set.of());
        Map<Credential, Long> registered = new HashMap<>();
        for (Credential credential : credentials) {
          if (tip.isStakeRegistered(credential)) {
            registered.put(credential, 0L);
          }
        }
        return new Accounts(Set.copyOf(credentials), registered, 0);
      }

      @Override
      public long accountsVersion() {
        return 0;
      }
    };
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
    return infoProposal(Credential.keyHash(filled(28, 0x60)));
  }

  private static Governance.ProposalProcedure infoProposal(Credential account) {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) (account.isScript() ? 0xF0 : 0xE0);
    System.arraycopy(account.hash(), 0, rewardAccount, 1, 28);
    return new Governance.ProposalProcedure(
        0, rewardAccount, new Governance.GovAction.InfoAction());
  }

  private static Transaction proposalWithCertificate(
      int tag, Transaction.Input input, Credential account, boolean register) {
    return governanceTx(
        tag,
        input,
        certificates(account, register),
        new Governance.TxGovernance(List.of(infoProposal(account)), Map.of()));
  }

  private static Transaction certificateTx(
      int tag, Transaction.Input input, Credential account, boolean register) {
    return governanceTx(tag, input, certificates(account, register), Governance.TxGovernance.EMPTY);
  }

  private static Certificates certificates(Credential account, boolean register) {
    return new Certificates(
        register ? 1 : 0,
        register ? 0 : 1,
        false,
        0,
        0,
        List.of(
            register
                ? new Cert.RegStaking(account, OptionalLong.empty())
                : new Cert.UnRegStaking(account, OptionalLong.empty())));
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
    return governanceTx(tag, input, Certificates.NONE, governance);
  }

  private static Transaction governanceTx(
      int tag,
      Transaction.Input input,
      Certificates certificates,
      Governance.TxGovernance governance) {
    return new Transaction(
        id(tag),
        List.of(input),
        List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.noCredential(), Transaction.Value.ada(1_000))),
        0,
        0,
        0,
        certificates,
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
    return MempoolTxs.signedOf(tx);
  }

  private static WitnessSet noWits() {
    return new WitnessSet(List.of());
  }

  private static boolean applies(LedgerValidator validator, Transaction tx) {
    validator.applyTransaction(tx, MempoolTxs.voterSignatures(tx));
    return true;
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
