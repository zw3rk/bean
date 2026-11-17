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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Shared fixture of the NDC-4 committee regressions: a one-input ledger, a committee state, a
 * governance state holding one tabled info action to vote on (and optionally a tabled {@code
 * UpdateCommittee}), and the validators and transactions over them.
 */
final class Ndc4CommitteeFixture {

  /** A current committee member's cold credential. */
  static final Credential MEMBER = Credential.keyHash(filled(28, 0x01));

  /** A cold credential that is no member and is proposed by nothing. */
  static final Credential STRANGER = Credential.keyHash(filled(28, 0x02));

  /** A cold credential only a tabled UpdateCommittee proposes. */
  static final Credential CANDIDATE = Credential.keyHash(filled(28, 0x03));

  static final Credential HOT = Credential.keyHash(filled(28, 0x11));
  static final Credential HOT_OTHER = Credential.keyHash(filled(28, 0x12));

  static final byte[] TABLED_TX = id(0x70);
  static final Governance.GovActionId TABLED = new Governance.GovActionId(TABLED_TX, 0);
  static final Transaction.Input INPUT = new Transaction.Input(filled(32, 0x41), 0);

  private static final Credential RETURN_ACCOUNT = Credential.keyHash(filled(28, 0x60));

  private Ndc4CommitteeFixture() {}

  /** A known committee: {@code authorizations} (empty value = resigned) over {@code members}. */
  static ConstitutionalCommitteeState committee(
      Map<Credential, Optional<Credential>> authorizations, Credential... members) {
    Map<Credential, Long> terms = new HashMap<>();
    for (Credential member : members) {
      terms.put(member, 200L);
    }
    return ConstitutionalCommitteeState.of(authorizations, terms);
  }

  static CertState certState(ConstitutionalCommitteeState committee) {
    return CertState.EMPTY.withCommittee(committee);
  }

  /**
   * A governance state with the tabled info action, plus an UpdateCommittee adding {@code cold}.
   */
  static GovState gov(Credential... proposedMembers) {
    List<Governance.ProposalProcedure> proposals = new java.util.ArrayList<>();
    proposals.add(proposal(new Governance.GovAction.InfoAction()));
    if (proposedMembers.length > 0) {
      List<Governance.CommitteeMember> added = new java.util.ArrayList<>();
      for (Credential cold : proposedMembers) {
        added.add(new Governance.CommitteeMember(cold, 300L));
      }
      proposals.add(
          proposal(
              new Governance.GovAction.UpdateCommittee(
                  Optional.empty(),
                  List.of(),
                  added,
                  new Governance.UnitInterval(BigInteger.ONE, BigInteger.TWO))));
    }
    GovState state = GovState.EMPTY;
    for (int i = 0; i < proposals.size(); i++) {
      state =
          state.applyTx(
              i == 0 ? TABLED_TX : id(0x71 + i),
              new Governance.TxGovernance(List.of(proposals.get(i)), Map.of()));
    }
    return state;
  }

  static Governance.ProposalProcedure proposal(Governance.GovAction action) {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    System.arraycopy(RETURN_ACCOUNT.hash(), 0, rewardAccount, 1, 28);
    return new Governance.ProposalProcedure(0, rewardAccount, action);
  }

  /**
   * A validator armed like the mempool's: registration rules on, {@code protocolMajor} enacted,
   * governance state pinned; certificate state required only when asked.
   */
  static LedgerValidator armed(
      CertState certState, GovState gov, int protocolMajor, boolean requireCertState) {
    LedgerValidator validator = validator(certState, gov, protocolMajor);
    validator.enforceRegistrationRules();
    if (requireCertState) {
      validator.requireCertState();
    }
    return validator;
  }

  /** An unarmed validator, as the followed-block path builds it. */
  static LedgerValidator validator(CertState certState, GovState gov, int protocolMajor) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(INPUT, UtxoEntry.ofCoin(1_000));
    LedgerValidator validator = new LedgerValidator(utxo, new ProtocolParams(0, 0));
    validator.setProtocolMajor(protocolMajor);
    validator.setCertState(certState);
    validator.setGovState(gov);
    return validator;
  }

  static Certificates certs(Cert... certs) {
    return new Certificates(0, 0, false, 0, 0, List.of(certs));
  }

  static Governance.TxGovernance votes(Governance.Voter... voters) {
    Map<Governance.Voter, Map<Governance.GovActionId, Governance.Vote>> votes =
        new java.util.LinkedHashMap<>();
    for (Governance.Voter voter : voters) {
      votes.put(voter, Map.of(TABLED, Governance.Vote.YES));
    }
    return new Governance.TxGovernance(List.of(), votes);
  }

  static Governance.Voter hotKey(Credential hot) {
    return new Governance.Voter(
        hot.isScript() ? Governance.Role.CC_HOT_SCRIPT : Governance.Role.CC_HOT_KEY, hot.hash());
  }

  static Transaction tx(int seed, Certificates certs, Governance.TxGovernance governance) {
    return tx(seed, INPUT, certs, governance);
  }

  /** The output a transaction made by {@link #tx} creates, for a chained follow-up. */
  static Transaction.Input outputOf(int seed) {
    return new Transaction.Input(id(seed), 0);
  }

  static Transaction tx(
      int seed, Transaction.Input in, Certificates certs, Governance.TxGovernance governance) {
    return new Transaction(
        id(seed),
        List.of(in),
        List.of(new Transaction.Output(
                com.zw3rk.bean.ledger.conway.MempoolTxs.spenderAddress(), Transaction.Value.ada(1_000))),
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

  static Transaction withCerts(int seed, Cert... certs) {
    return tx(seed, certs(certs), Governance.TxGovernance.EMPTY);
  }

  static Transaction withCertsOver(int seed, Transaction.Input in, Cert... certs) {
    return tx(seed, in, certs(certs), Governance.TxGovernance.EMPTY);
  }

  static Transaction withVotes(int seed, Governance.Voter... voters) {
    return tx(seed, Certificates.NONE, votes(voters));
  }

  static ConwayBlockBody.BlockTransaction inBlock(Transaction tx) {
    return new ConwayBlockBody.BlockTransaction(
        tx,
        filled(10, 0),
        // A chained follow-up spends a fixture output, which pays the spender (F4). RV1: a key
        // voter the test key ring owns signs too (Conway/UTxO.hs:182-195, voterWitnesses).
        com.zw3rk.bean.ledger.conway.MempoolTxs.withVoterSignatures(
            tx,
            new WitnessSet(
                List.of(com.zw3rk.bean.ledger.conway.MempoolTxs.spender().sign(tx.txId())))),
        filled(10, 0),
        null,
        true);
  }

  /** The structured error {@code tx} is refused with by the armed state rules, or empty. */
  static Optional<ConwayApplyTxErr> structuredRefusal(LedgerValidator validator, Transaction tx) {
    try {
      validator.requireLevelStateRules(tx);
      return Optional.empty();
    } catch (ValidationException refused) {
      return Optional.of(
          refused
              .structuredError()
              .orElseThrow(
                  () -> new AssertionError("refused without a structured error: " + refused)));
    }
  }

  /** The refusal of {@code tx} by the armed state rules, rendered by {@link #describe}. */
  static String refusal(LedgerValidator validator, Transaction tx) {
    return describe(
        structuredRefusal(validator, tx).orElseThrow(() -> new AssertionError("accepted")));
  }

  /**
   * A stable rendering of the committee failures: the records hold byte arrays, whose {@code
   * equals} is identity.
   */
  static String describe(ConwayApplyTxErr error) {
    return switch (error) {
      case ConwayApplyTxErr.UnknownCommitteeMember e -> "Unknown:" + cred(e.member());
      case ConwayApplyTxErr.CommitteeHasPreviouslyResigned e -> "Resigned:" + cred(e.member());
      case ConwayApplyTxErr.UnelectedCommitteeVoters e ->
          "Unelected:" + e.hotCredentials().stream().map(Ndc4CommitteeFixture::cred).toList();
      case ConwayApplyTxErr.VotersDoNotExist e ->
          "NoVoter:"
              + e.voters().stream()
                  .map(v -> v.tag() + "/" + java.util.HexFormat.of().formatHex(v.hash(), 0, 2))
                  .toList();
      default -> error.getClass().getSimpleName();
    };
  }

  static String cred(ConwayApplyTxErr.Cred c) {
    return (c.kind() == 1 ? "script:" : "key:")
        + java.util.HexFormat.of().formatHex(c.hash(), 0, 2);
  }

  static String cred(Credential c) {
    return (c.isScript() ? "script:" : "key:") + java.util.HexFormat.of().formatHex(c.hash(), 0, 2);
  }

  static String unknown(Credential c) {
    return "Unknown:" + cred(c);
  }

  static String resigned(Credential c) {
    return "Resigned:" + cred(c);
  }

  static ConwayApplyTxErr.Cred wire(Credential credential) {
    return new ConwayApplyTxErr.Cred(credential.isScript() ? 1 : 0, credential.hash());
  }

  static byte[] id(int tag) {
    return Blake2b.hash256(new byte[] {0x4e, 0x44, 0x43, (byte) tag});
  }

  static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }
}
