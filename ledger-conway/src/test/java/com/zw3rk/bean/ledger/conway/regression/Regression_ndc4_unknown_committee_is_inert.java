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

import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.armed;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.certState;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.committee;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.gov;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.hotKey;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.tx;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.votes;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * NDC-4 (committee), supervisor findings NDC-B1 and the integration review's NPE.
 *
 * <p><b>NDC-B1.</b> An unwired committee ({@link ConstitutionalCommitteeState#UNKNOWN}: any boot
 * without a RATIFY seed) neither judges nor refuses. Upstream accepts an elected member's vote and
 * hot key rotation, and the contract of the seam is that UNKNOWN claims nothing; refusing every
 * committee transaction at admission, at held-set revalidation, at the forge re-check and at
 * Dijkstra admission refused what the chain accepts. Only a known committee is judged. Each path is
 * pinned below by a (+) test (UNKNOWN is inert) and a (-) twin (the same shape over a KNOWN
 * committee is refused), on a validator that fails closed on missing state like production's.
 *
 * <p><b>NPE.</b> {@code requireDRepRegistrations} enters its certificate loop for a committee
 * certificate when no DRep registrations are wired; the DELEG arms (a vote delegation to a DRep)
 * dereferenced them unguarded, so a committee-known, DReps-unwired pass threw a {@code
 * NullPointerException} for a transaction that carries both kinds of certificate.
 */
final class Regression_ndc4_unknown_committee_is_inert {

  // HC29: the mempool admits these transactions from their bytes, so each credential that
  // authorises one is a test-ring key whose witness is real (the fixture's are bare hashes).
  private static final Credential MEMBER = Credential.keyHash(MempoolTxs.keyHash(0x01));
  private static final Credential STRANGER = Credential.keyHash(MempoolTxs.keyHash(0x02));
  private static final Credential HOT = Credential.keyHash(MempoolTxs.keyHash(0x11));

  private static final int PV = 10;

  private static final Credential DREP = Credential.keyHash(MempoolTxs.keyHash(0x31));
  private static final Credential STAKE = Credential.keyHash(MempoolTxs.keyHash(0x32));

  private static Cert voteDelegationToDRep() {
    return new Cert.DelegStaking(STAKE, new Cert.Delegatee.Vote(new Cert.DRep.Cred(DREP)));
  }

  // ---- the integration NPE --------------------------------------------------------------------

  /**
   * (+) A committee is known, no DRep registrations are wired, and the transaction carries a
   * committee certificate beside a vote delegation to a DRep: the DRep arms are skipped (nothing is
   * known about DReps) and the committee arm judges, with no NullPointerException.
   */
  @Test
  void aKnownCommitteeWithUnwiredDRepsSkipsTheDRepArmsOfAMixedTransaction() {
    LedgerValidator v = armed(certState(committee(Map.of(), MEMBER)), gov(), PV, false);
    Transaction mixed =
        tx(
            40,
            Ndc4CommitteeFixture.certs(
                new Cert.AuthHotCommittee(MEMBER, HOT), voteDelegationToDRep()),
            Governance.TxGovernance.EMPTY);
    assertDoesNotThrow(() -> v.requireLevelStateRules(mixed));
  }

  /**
   * (-) ...the committee arm of that same pass still judges: a stranger is refused, not skipped.
   */
  @Test
  void theCommitteeArmStillJudgesInThatPass() {
    LedgerValidator v = armed(certState(committee(Map.of(), MEMBER)), gov(), PV, false);
    Transaction mixed =
        tx(
            41,
            Ndc4CommitteeFixture.certs(
                new Cert.AuthHotCommittee(STRANGER, HOT), voteDelegationToDRep()),
            Governance.TxGovernance.EMPTY);
    ValidationException refused =
        assertThrows(ValidationException.class, () -> v.requireLevelStateRules(mixed));
    assertEquals(
        "Unknown:" + Ndc4CommitteeFixture.cred(STRANGER),
        Ndc4CommitteeFixture.describe(refused.structuredError().orElseThrow()));
  }

  /**
   * (-) Under requireCertState the same DReps-unwired pass fails closed, as a refusal, not an NPE.
   */
  @Test
  void aValidatorThatRequiresCertStateRefusesUnwiredDRepsAsARefusal() {
    LedgerValidator v = armed(certState(committee(Map.of(), MEMBER)), gov(), PV, true);
    Transaction mixed =
        tx(
            42,
            Ndc4CommitteeFixture.certs(
                new Cert.AuthHotCommittee(MEMBER, HOT), voteDelegationToDRep()),
            Governance.TxGovernance.EMPTY);
    ValidationException refused =
        assertThrows(ValidationException.class, () -> v.requireLevelStateRules(mixed));
    assertTrue(
        refused.getMessage().contains("certificate state unavailable"), refused.getMessage());
  }

  // ---- NDC-B1 at the validator ----------------------------------------------------------------

  /**
   * (+) UNKNOWN does not refuse a committee vote or a hot-key rotation, on a fail-closed validator.
   */
  @Test
  void anUnknownCommitteeAdmitsAVoteAndARotationOnAFailClosedValidator() {
    LedgerValidator v = armed(certState(ConstitutionalCommitteeState.UNKNOWN), gov(), PV, true);
    assertDoesNotThrow(
        () -> v.requireLevelStateRules(Ndc4CommitteeFixture.withVotes(43, hotKey(HOT))));
    assertDoesNotThrow(
        () ->
            v.requireLevelStateRules(
                Ndc4CommitteeFixture.withCerts(44, new Cert.AuthHotCommittee(MEMBER, HOT))));
  }

  /** (-) The twin over a KNOWN committee refuses both. */
  @Test
  void aKnownCommitteeRefusesTheSameVoteAndRotation() {
    LedgerValidator v = armed(certState(committee(Map.of(), MEMBER)), gov(), PV, true);
    assertThrows(
        ValidationException.class,
        () -> v.requireLevelStateRules(Ndc4CommitteeFixture.withVotes(45, hotKey(HOT))));
    assertThrows(
        ValidationException.class,
        () ->
            v.requireLevelStateRules(
                Ndc4CommitteeFixture.withCerts(46, new Cert.AuthHotCommittee(STRANGER, HOT))));
  }

  /** (+) The full admission entry point (applyTransaction's rule list) is as inert. */
  @Test
  void aValidatorWithNoCertStatePinnedIsInert() {
    LedgerValidator v = armed(null, gov(), PV, true);
    assertDoesNotThrow(
        () -> v.requireLevelStateRules(Ndc4CommitteeFixture.withVotes(47, hotKey(HOT))));
  }

  // ---- NDC-B1 through the mempool: admission, held-set revalidation, forge re-check -----------

  private static Mempool mempool(
      AtomicReference<ConstitutionalCommitteeState> tip, Transaction.Input... inputs) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    for (Transaction.Input in : inputs) {
      utxo.put(in, UtxoEntry.ofCoin(1_000));
    }
    Mempool mempool = new Mempool(utxo, new ProtocolParams(0, 0), -1, 1 << 20);
    mempool.setGovStateSource(() -> gov());
    mempool.requireGovState();
    mempool.setCertStateSource((credentials, pools) -> CertState.EMPTY.withCommittee(tip.get()));
    mempool.requireCertState();
    mempool.setProtocolMajor(PV);
    return mempool;
  }

  private static Transaction.Input input(int tag) {
    return new Transaction.Input(Ndc4CommitteeFixture.filled(32, tag), 0);
  }

  private static Mempool.Tx held(Transaction tx) {
    return MempoolTxs.signedOf(tx);
  }

  /** (+) Admission: UNKNOWN admits a committee certificate and a committee vote. */
  @Test
  void admissionAdmitsCommitteeTransactionsWhileTheCommitteeIsUnknown() {
    Transaction.Input a = input(50);
    Transaction.Input b = input(51);
    Mempool m = mempool(new AtomicReference<>(ConstitutionalCommitteeState.UNKNOWN), a, b);
    assertTrue(
        m.add(
            held(
                tx(
                    50,
                    a,
                    Ndc4CommitteeFixture.certs(new Cert.AuthHotCommittee(MEMBER, HOT)),
                    Governance.TxGovernance.EMPTY))));
    assertTrue(m.add(held(tx(51, b, Certificates.NONE, votes(hotKey(HOT))))));
  }

  /** (-) Admission: a KNOWN committee refuses the same two transactions. */
  @Test
  void admissionRefusesThemOverAKnownCommittee() {
    Transaction.Input a = input(52);
    Transaction.Input b = input(53);
    Mempool m = mempool(new AtomicReference<>(committee(Map.of(), MEMBER)), a, b);
    assertFalse(
        m.add(
            held(
                tx(
                    52,
                    a,
                    Ndc4CommitteeFixture.certs(new Cert.AuthHotCommittee(STRANGER, HOT)),
                    Governance.TxGovernance.EMPTY))));
    assertFalse(m.add(held(tx(53, b, Certificates.NONE, votes(hotKey(HOT))))));
  }

  /**
   * (+) Held-set revalidation and the forge re-check: transactions admitted while the committee was
   * unknown survive a revalidation and are packed, with the committee still unknown.
   */
  @Test
  void revalidationAndTheForgeRecheckKeepWhatWasAdmittedWhileUnknown() {
    Transaction.Input a = input(54);
    Transaction.Input b = input(55);
    AtomicReference<ConstitutionalCommitteeState> tip =
        new AtomicReference<>(ConstitutionalCommitteeState.UNKNOWN);
    Mempool m = mempool(tip, a, b);
    assertTrue(
        m.add(
            held(
                tx(
                    54,
                    a,
                    Ndc4CommitteeFixture.certs(new Cert.AuthHotCommittee(MEMBER, HOT)),
                    Governance.TxGovernance.EMPTY))));
    assertTrue(m.add(held(tx(55, b, Certificates.NONE, votes(hotKey(HOT))))));

    m.revalidate();
    List<Mempool.Tx> snapshot = m.snapshot();
    assertEquals(2, snapshot.size(), "revalidation drops nothing while the committee is unknown");
    assertEquals(
        2, Mempool.retainForgeable(snapshot, snapshot, null, m.forgeValidationState()).size());
  }

  /**
   * (-) The same held set over a committee that becomes known and does not seat the voter: the
   * revalidation drops the vote and the forge re-check does not pack it. Only a known committee
   * judges.
   */
  @Test
  void onceTheCommitteeIsKnownRevalidationAndTheForgeRecheckJudge() {
    Transaction.Input b = input(56);
    AtomicReference<ConstitutionalCommitteeState> tip =
        new AtomicReference<>(ConstitutionalCommitteeState.UNKNOWN);
    Mempool m = mempool(tip, b);
    assertTrue(m.add(held(tx(56, b, Certificates.NONE, votes(hotKey(HOT))))));
    List<Mempool.Tx> before = m.snapshot();

    tip.set(committee(Map.of(), MEMBER)); // known, and HOT is authorised by nobody
    assertTrue(
        Mempool.retainForgeable(before, before, null, m.forgeValidationState()).isEmpty(),
        "a vote by an unauthorised hot credential must not be signed once the committee is known");
    m.revalidate();
    assertTrue(m.snapshot().isEmpty());
  }
}
