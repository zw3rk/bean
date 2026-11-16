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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerValidator.RegistrationRule;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * The mempool's registration rules over the state the node really gives it: a {@link
 * LedgerStateTracker} as the reward-account view and its targeted {@code certStateForValidation}
 * projection as the certificate source, wired as {@code
 * StatefulValidationWiring.wireLedgerStateIntoMempool} wires them.
 *
 * <p>The rules themselves are pinned per defect in {@code ledger-conway} (P4, P3, E10, A16, Q13),
 * over hand-built views. What can still go wrong between them and the node is the projection: it
 * answers only for the credentials a pass asks about, so a credential the pass forgot to request
 * reads as not registered and its transaction is refused for no reason. This test asks through the
 * real one.
 *
 * <p>cardano-ledger {@code a8202cd7f3}, {@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules}:
 * {@code GovCert.hs:210-212} and {@code :234-242}, {@code Deleg.hs:236-238} and {@code :243-275},
 * {@code Gov.hs:593-604}.
 */
final class Regression_b002_registration_rules_over_the_tracker_projection {

  private static final Credential DREP = Credential.keyHash(MempoolTxs.keyHash(0x41));
  private static final Credential STRANGER = Credential.keyHash(MempoolTxs.keyHash(0x42));
  private static final Credential STAKE = Credential.keyHash(MempoolTxs.keyHash(0x43));
  private static final Credential RETURN_ACCOUNT = Credential.keyHash(MempoolTxs.keyHash(0x60));

  private static final byte[] TABLED_TX = id(0x70);
  private static final Governance.GovActionId TABLED = new Governance.GovActionId(TABLED_TX, 0);
  private static final GovState GOV =
      GovState.EMPTY.applyTx(
          TABLED_TX, new Governance.TxGovernance(List.of(infoProposal()), Map.of()));

  /** DRep certificates and DRep voters, against the DRep record the ledger state folds. */
  @Test
  void dRepCertificatesAndVotersAreJudgedAgainstTheLedgersDRepRecord() {
    LedgerState state = new LedgerState();
    state.applyStakeCerts(StakeDelegationCerts.fromTxBody(drepCertBody(16, DREP)));
    Mempool mempool = wired(state, 6);

    // (+) the registered DRep votes and deregisters; (−) a stranger does neither.
    assertTrue(mempool.add(held(vote(1, input(1), DREP))), "a registered DRep's vote");
    assertFalse(mempool.add(held(vote(2, input(2), STRANGER))), "VotersDoNotExist");
    assertFalse(mempool.add(held(drepCert(3, input(2), unreg(STRANGER)))), "DRepNotRegistered");
    assertFalse(mempool.add(held(drepCert(4, input(2), reg(DREP)))), "DRepAlreadyRegistered");
    assertTrue(mempool.add(held(drepCert(5, input(3), reg(STRANGER)))), "a first registration");
    assertEquals(1, count(mempool, RegistrationRule.VOTER_NOT_REGISTERED));
    assertEquals(1, count(mempool, RegistrationRule.DREP_NOT_REGISTERED));
    assertEquals(1, count(mempool, RegistrationRule.DREP_ALREADY_REGISTERED));

    // The chain deregisters the DRep: the held vote goes, the unrelated registration stays.
    state.applyStakeCerts(StakeDelegationCerts.fromTxBody(drepCertBody(17, DREP)));
    mempool.revalidate();

    assertEquals(1, mempool.snapshot().size(), "only the stranger's registration is still valid");
    assertEquals(2, count(mempool, RegistrationRule.VOTER_NOT_REGISTERED));
  }

  /** A proposal and a DRep vote in one transaction: one snapshot answers for both. */
  @Test
  void aProposalAndAVoteInOneTransactionAreBothResolved() {
    LedgerState state = new LedgerState();
    state.applyStakeCerts(StakeDelegationCerts.fromTxBody(drepCertBody(16, DREP)));
    state.seedRegisteredStake(List.of(RETURN_ACCOUNT));
    Mempool mempool = wired(state, 2);
    Governance.TxGovernance governance =
        new Governance.TxGovernance(
            List.of(infoProposal()), Map.of(voter(DREP), Map.of(TABLED, Governance.Vote.YES)));

    assertTrue(mempool.add(held(tx(1, input(1), Certificates.NONE, governance))));
    assertEquals(0, mempool.registrationRefusals().total());
  }

  /** Stake certificates, against the registered accounts and their reward balances. */
  @Test
  void stakeCertificatesAreJudgedAgainstTheLedgersAccounts() {
    LedgerState state = new LedgerState();
    state.seedRegisteredStake(List.of(STAKE));
    Mempool mempool = wired(state, 4);

    assertTrue(mempool.add(held(stakeCert(1, input(1), unregStake(STAKE)))), "an empty account");
    assertFalse(mempool.add(held(stakeCert(2, input(2), unregStake(STRANGER)))), "no account");
    assertFalse(
        mempool.add(
            held(
                stakeCert(
                    3,
                    input(2),
                    regStake(RETURN_ACCOUNT),
                    // HC29: the same credential registered twice by two different encodings,
                    // since a literally duplicated certificate is not decodable (OSet).
                    new Cert.RegStaking(RETURN_ACCOUNT, OptionalLong.empty())))));
    assertEquals(1, count(mempool, RegistrationRule.STAKE_NOT_REGISTERED));
    assertEquals(1, count(mempool, RegistrationRule.STAKE_ALREADY_REGISTERED));

    // The epoch boundary credits the account: the held deregistration would strand the rewards.
    state.seedRewards(Map.of(STAKE, 700L));
    mempool.revalidate();

    assertTrue(mempool.snapshot().isEmpty());
    assertEquals(1, count(mempool, RegistrationRule.STAKE_NONZERO_BALANCE));
  }

  // ---------------------------------------------------------------------------------------------
  // fixture
  // ---------------------------------------------------------------------------------------------

  /** A mempool over {@code inputs} funded inputs, wired to a tracker over {@code state}. */
  private static Mempool wired(LedgerState state, int inputs) {
    LedgerStateTracker tracker = new LedgerStateTracker(state, EpochSchedule.forNetwork("preview"));
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    for (int i = 1; i <= inputs; i++) {
      utxo.put(input(i), UtxoEntry.ofCoin(1_000));
    }
    Mempool mempool = new Mempool(utxo, new ProtocolParams(0, 0), -1, 1 << 20);
    mempool.setGovStateSource(() -> GOV);
    // StatefulValidationWiring.wireLedgerStateIntoMempool, the three lines that matter here:
    mempool.setRewardAccounts(tracker);
    mempool.setCertStateSource(tracker::certStateForValidation);
    mempool.requireCertState();
    return mempool;
  }

  private static long count(Mempool mempool, RegistrationRule rule) {
    return mempool.registrationRefusals().count(rule);
  }

  private static Governance.Voter voter(Credential drep) {
    return new Governance.Voter(Governance.Role.DREP_KEY, drep.hash());
  }

  private static Transaction vote(int seed, Transaction.Input in, Credential drep) {
    return tx(
        seed,
        in,
        Certificates.NONE,
        new Governance.TxGovernance(
            List.of(), Map.of(voter(drep), Map.of(TABLED, Governance.Vote.YES))));
  }

  private static Cert reg(Credential drep) {
    return new Cert.RegDRep(drep, 0, Optional.empty());
  }

  private static Cert unreg(Credential drep) {
    return new Cert.UnRegDRep(drep, 0);
  }

  private static Cert regStake(Credential stake) {
    return new Cert.RegStaking(stake, OptionalLong.of(0));
  }

  private static Cert unregStake(Credential stake) {
    return new Cert.UnRegStaking(stake, OptionalLong.of(0));
  }

  private static Transaction drepCert(int seed, Transaction.Input in, Cert... certs) {
    return stakeCert(seed, in, certs);
  }

  /** Certificates that declare a zero deposit or refund: the parameters of this fixture are 0. */
  private static Transaction stakeCert(int seed, Transaction.Input in, Cert... certs) {
    return tx(
        seed,
        in,
        // HC29: the summary counts what the encoded certificates decode to (legacy tags 0 and 1
        // count as registrations; the explicit-deposit forms 7 and 8 carry their amount instead).
        new Certificates(
            (int) java.util.Arrays.stream(certs).filter(c -> c instanceof Cert.RegStaking r && r.deposit().isEmpty()).count(),
            (int) java.util.Arrays.stream(certs).filter(c -> c instanceof Cert.UnRegStaking u && u.refund().isEmpty()).count(),
            false,
            0,
            0,
            List.of(certs)),
        Governance.TxGovernance.EMPTY);
  }

  private static Governance.ProposalProcedure infoProposal() {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    System.arraycopy(RETURN_ACCOUNT.hash(), 0, rewardAccount, 1, 28);
    return new Governance.ProposalProcedure(
        0, rewardAccount, new Governance.GovAction.InfoAction());
  }

  private static Transaction tx(
      int seed, Transaction.Input in, Certificates certs, Governance.TxGovernance governance) {
    return new Transaction(
        id(seed),
        List.of(in),
        List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.noCredential(), Transaction.Value.ada(1_000))),
        0,
        0,
        0,
        certs,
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

  /** {@code {4: [[16, [0, h], 0, null]]}} or {@code {4: [[17, [0, h], 0]]}}. */
  private static byte[] drepCertBody(int tag, Credential drep) {
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(4).writeArrayHeader(1);
    w.writeArrayHeader(tag == 16 ? 4 : 3).writeUInt(tag);
    w.writeArrayHeader(2).writeUInt(0).writeBytes(drep.hash());
    w.writeUInt(0);
    if (tag == 16) {
      w.writeNull();
    }
    return w.toByteArray();
  }

  private static Mempool.Tx held(Transaction tx) {
    return MempoolTxs.signedOf(tx);
  }

  private static Transaction.Input input(int tag) {
    return new Transaction.Input(filled(32, tag), 0);
  }

  private static byte[] id(int tag) {
    return Blake2b.hash256(new byte[] {0x52, 0x02, (byte) tag});
  }

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }
}
