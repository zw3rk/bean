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

import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.CANDIDATE;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.HOT;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.MEMBER;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.STRANGER;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.armed;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.certState;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.committee;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.gov;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.refusal;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.resigned;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.structuredRefusal;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.tx;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.unknown;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.withCerts;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * NDC-4 (committee): GOVCERT judges a committee hot-key authorisation (cert tag 14) and a
 * resignation (tag 15) against the committee state at the tip, as this transaction's earlier
 * certificates leave it.
 *
 * <p>The rule is {@code checkAndOverwriteCommitteeMemberState}, cardano-ledger {@code a8202cd7f3}
 * {@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:188-207} (the relays' {@code
 * cardano-ledger-conway-1.22.1.0}: {@code :191-210}, the same text; Dijkstra {@code d93c6546}
 * {@code Rules/GovCert.hs:116} reuses the Conway transition):
 *
 * <pre>{@code
 * failOnJust coldCredResigned $ injectFailure . ConwayCommitteeHasPreviouslyResigned
 * isCurrentMember || isPotentialFutureMember ?! (injectFailure . ConwayCommitteeIsUnknown) coldCred
 * }</pre>
 *
 * Fixtures 00201, 00204, 00205, 00220 (CommitteeIsUnknown) and 00206-00210, 00217
 * (CommitteeHasPreviouslyResigned).
 */
final class Regression_ndc4_committee_certificates_judged_at_the_tip {

  private static final int PV = 10;

  private static LedgerValidator validator(ConstitutionalCommitteeState committee, GovState gov) {
    return armed(certState(committee), gov, PV, true);
  }

  private static ConstitutionalCommitteeState electedMember() {
    return committee(Map.of(), MEMBER);
  }

  private static ConstitutionalCommitteeState resignedMember() {
    return committee(Map.of(MEMBER, Optional.empty()), MEMBER);
  }

  // ---- (+) the valid neighbours ---------------------------------------------------------------

  /** (+) An elected member authorises a hot credential. */
  @Test
  void anElectedMemberMayAuthoriseAHotCredential() {
    assertEquals(
        Optional.empty(),
        structuredRefusal(
            validator(electedMember(), gov()),
            withCerts(1, new Cert.AuthHotCommittee(MEMBER, HOT))));
  }

  /** (+) An elected member may resign. */
  @Test
  void anElectedMemberMayResign() {
    assertEquals(
        Optional.empty(),
        structuredRefusal(
            validator(electedMember(), gov()), withCerts(2, new Cert.ResignColdCommittee(MEMBER))));
  }

  /** (+) A cold credential a TABLED UpdateCommittee adds is a potential future member. */
  @Test
  void aPotentialFutureMemberMayAuthoriseAHotCredential() {
    assertEquals(
        Optional.empty(),
        structuredRefusal(
            validator(electedMember(), gov(CANDIDATE)),
            withCerts(3, new Cert.AuthHotCommittee(CANDIDATE, HOT))));
  }

  /** (+) A resignation of a potential future member is judged the same way. */
  @Test
  void aPotentialFutureMemberMayResign() {
    assertEquals(
        Optional.empty(),
        structuredRefusal(
            validator(electedMember(), gov(CANDIDATE)),
            withCerts(4, new Cert.ResignColdCommittee(CANDIDATE))));
  }

  /** (+) CERTS applies certificates in order: authorising and then resigning is accepted. */
  @Test
  void anAuthorisationThenAResignationInOneTransactionIsAccepted() {
    assertEquals(
        Optional.empty(),
        structuredRefusal(
            validator(electedMember(), gov()),
            withCerts(
                5, new Cert.AuthHotCommittee(MEMBER, HOT), new Cert.ResignColdCommittee(MEMBER))));
  }

  // ---- (-) CommitteeIsUnknown (Sum 5) ---------------------------------------------------------

  /** (-) 00204: a cold credential that is neither a member nor proposed. */
  @Test
  void anAuthorisationOfAnUnknownColdCredentialIsRefused() {
    assertEquals(
        unknown(STRANGER),
        refusal(
            validator(electedMember(), gov()),
            withCerts(6, new Cert.AuthHotCommittee(STRANGER, HOT))));
  }

  /** (-) 00220: the same for a resignation. */
  @Test
  void aResignationOfAnUnknownColdCredentialIsRefused() {
    assertEquals(
        unknown(STRANGER),
        refusal(
            validator(electedMember(), gov()),
            withCerts(7, new Cert.ResignColdCommittee(STRANGER))));
  }

  /**
   * (-) 00201 / 00205: the UpdateCommittee this transaction itself tables does not count. GOV runs
   * after CERTS, and the proposals GOVCERT reads are the governance state before the transaction.
   */
  @Test
  void theUpdateCommitteeOfTheSameTransactionDoesNotCount() {
    Governance.TxGovernance proposes =
        new Governance.TxGovernance(
            List.of(
                Ndc4CommitteeFixture.proposal(
                    new Governance.GovAction.UpdateCommittee(
                        Optional.empty(),
                        List.of(),
                        List.of(new Governance.CommitteeMember(CANDIDATE, 300L)),
                        new Governance.UnitInterval(
                            java.math.BigInteger.ONE, java.math.BigInteger.TWO)))),
            Map.of());
    Transaction auth =
        tx(8, Ndc4CommitteeFixture.certs(new Cert.AuthHotCommittee(CANDIDATE, HOT)), proposes);
    Transaction resign =
        tx(9, Ndc4CommitteeFixture.certs(new Cert.ResignColdCommittee(CANDIDATE)), proposes);
    assertEquals(unknown(CANDIDATE), refusal(validator(electedMember(), gov()), auth));
    assertEquals(unknown(CANDIDATE), refusal(validator(electedMember(), gov()), resign));
  }

  /** (-) A key credential is not the script credential with the same 28 bytes. */
  @Test
  void aScriptColdCredentialIsNotTheMemberKeyWithTheSameHash() {
    Credential script = Credential.scriptHash(MEMBER.hash());
    assertEquals(
        unknown(script),
        refusal(
            validator(electedMember(), gov()),
            withCerts(10, new Cert.AuthHotCommittee(script, HOT))));
  }

  /** (-) An empty committee (upstream SNothing) knows nobody. */
  @Test
  void anEmptyCommitteeKnowsNoColdCredential() {
    assertEquals(
        unknown(MEMBER),
        refusal(
            validator(ConstitutionalCommitteeState.EMPTY, gov()),
            withCerts(11, new Cert.AuthHotCommittee(MEMBER, HOT))));
  }

  // ---- (-) CommitteeHasPreviouslyResigned (Sum 3) ---------------------------------------------

  /** (-) 00206: an authorisation for a member that has resigned. */
  @Test
  void anAuthorisationForAResignedMemberIsRefused() {
    assertEquals(
        resigned(MEMBER),
        refusal(
            validator(resignedMember(), gov()),
            withCerts(12, new Cert.AuthHotCommittee(MEMBER, HOT))));
  }

  /** (-) 00207: a second resignation. */
  @Test
  void aSecondResignationIsRefused() {
    assertEquals(
        resigned(MEMBER),
        refusal(
            validator(resignedMember(), gov()),
            withCerts(13, new Cert.ResignColdCommittee(MEMBER))));
  }

  /** (-) 00208: a resignation earlier in the same transaction is seen by a later authorisation. */
  @Test
  void anAuthorisationAfterTheSameTransactionsResignationIsRefused() {
    assertEquals(
        resigned(MEMBER),
        refusal(
            validator(electedMember(), gov()),
            withCerts(
                14, new Cert.ResignColdCommittee(MEMBER), new Cert.AuthHotCommittee(MEMBER, HOT))));
  }

  /** (-) 00209: a second resignation in the same transaction. */
  @Test
  void aSecondResignationInTheSameTransactionIsRefused() {
    assertEquals(
        resigned(MEMBER),
        refusal(
            validator(electedMember(), gov()),
            withCerts(
                15, new Cert.ResignColdCommittee(MEMBER), new Cert.ResignColdCommittee(MEMBER))));
  }

  /**
   * (-) 00210 / 00217: resigned AND no longer elected reports PreviouslyResigned, not Unknown: the
   * resignation test comes first.
   */
  @Test
  void aResignedUnelectedMemberIsReportedAsPreviouslyResignedNotUnknown() {
    ConstitutionalCommitteeState resignedAndGone =
        committee(Map.of(STRANGER, Optional.empty()), MEMBER);
    assertEquals(
        resigned(STRANGER),
        refusal(
            validator(resignedAndGone, gov()),
            withCerts(16, new Cert.AuthHotCommittee(STRANGER, HOT))));
    assertEquals(
        resigned(STRANGER),
        refusal(
            validator(resignedAndGone, gov()),
            withCerts(17, new Cert.ResignColdCommittee(STRANGER))));
  }

  // ---- availability ---------------------------------------------------------------------------

  /**
   * (+) NDC-B1: an unwired committee neither judges nor refuses a committee certificate, even on a
   * validator that fails closed on missing certificate state. Upstream accepts an elected member's
   * hot key rotation; a node that merely lacks the committee view must not refuse it.
   */
  @Test
  void anUnwiredCommitteeNeitherJudgesNorRefusesUnderRequireCertState() {
    LedgerValidator v = armed(certState(ConstitutionalCommitteeState.UNKNOWN), gov(), PV, true);
    assertDoesNotThrow(
        () -> v.requireLevelStateRules(withCerts(18, new Cert.AuthHotCommittee(MEMBER, HOT))));
    assertDoesNotThrow(
        () -> v.requireLevelStateRules(withCerts(21, new Cert.ResignColdCommittee(STRANGER))));
  }

  /** (-) ...while a KNOWN committee under the same posture is judged: only UNKNOWN is inert. */
  @Test
  void aKnownCommitteeIsStillJudgedUnderRequireCertState() {
    LedgerValidator v = armed(certState(electedMember()), gov(), PV, true);
    assertEquals(
        unknown(STRANGER), refusal(v, withCerts(22, new Cert.AuthHotCommittee(STRANGER, HOT))));
  }

  /**
   * (+) A validator with no certificate state pinned at all (a committee-only transaction that
   * opened no pass) is as inert as an unwired committee.
   */
  @Test
  void noPinnedCertificateStateIsInertForACommitteeCertificate() {
    LedgerValidator v = armed(null, gov(), PV, true);
    assertDoesNotThrow(
        () -> v.requireLevelStateRules(withCerts(23, new Cert.AuthHotCommittee(MEMBER, HOT))));
  }

  /** (+) Without that posture an unwired committee judges nothing, never a false refusal. */
  @Test
  void anUnwiredCommitteeIsInertWithoutRequireCertState() {
    LedgerValidator v = armed(certState(ConstitutionalCommitteeState.UNKNOWN), gov(), PV, false);
    assertDoesNotThrow(
        () -> v.requireLevelStateRules(withCerts(19, new Cert.AuthHotCommittee(STRANGER, HOT))));
  }

  /** (+) The rules belong to the armed (admission) validator only. */
  @Test
  void anUnarmedValidatorDoesNotJudgeCommitteeCertificates() {
    LedgerValidator v = Ndc4CommitteeFixture.validator(certState(electedMember()), gov(), PV);
    assertDoesNotThrow(
        () -> v.requireLevelStateRules(withCerts(20, new Cert.AuthHotCommittee(STRANGER, HOT))));
  }

  /** (-) A missing governance state cannot show a proposal: fail closed when required. */
  @Test
  void aMissingGovernanceStateFailsClosedWhenRequired() {
    LedgerValidator v = armed(certState(electedMember()), null, PV, true);
    v.requireGovState();
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                v.requireLevelStateRules(withCerts(21, new Cert.AuthHotCommittee(STRANGER, HOT))));
    assertTrue(refused.getMessage().contains("governance state unavailable"), refused.getMessage());
  }

  /** (+) A member needs no governance state: its membership is the committee's. */
  @Test
  void aMemberIsJudgedWithoutAGovernanceState() {
    LedgerValidator v = armed(certState(electedMember()), null, PV, true);
    v.requireGovState();
    assertDoesNotThrow(
        () -> v.requireLevelStateRules(withCerts(22, new Cert.AuthHotCommittee(MEMBER, HOT))));
  }

  // ---- the registration-rule counters ---------------------------------------------------------

  /** The mempool counts refusals per rule; both certificate failures are named. */
  @Test
  void theRefusalsAreNamedAsRegistrationRules() {
    ValidationException unknown =
        assertThrows(
            ValidationException.class,
            () ->
                validator(electedMember(), gov())
                    .requireLevelStateRules(
                        withCerts(23, new Cert.AuthHotCommittee(STRANGER, HOT))));
    ValidationException resigned =
        assertThrows(
            ValidationException.class,
            () ->
                validator(resignedMember(), gov())
                    .requireLevelStateRules(withCerts(24, new Cert.AuthHotCommittee(MEMBER, HOT))));
    assertEquals(
        Optional.of(LedgerValidator.RegistrationRule.COMMITTEE_UNKNOWN),
        LedgerValidator.RegistrationRule.of(unknown));
    assertEquals(
        Optional.of(LedgerValidator.RegistrationRule.COMMITTEE_RESIGNED),
        LedgerValidator.RegistrationRule.of(resigned));
  }

  /** The tabled-proposal lookup reads {@code UpdateCommittee} only. */
  @Test
  void aTabledNonCommitteeActionProposesNobody() {
    assertInstanceOf(GovState.class, gov());
    assertEquals(
        unknown(CANDIDATE),
        refusal(
            validator(electedMember(), gov()),
            withCerts(25, new Cert.AuthHotCommittee(CANDIDATE, HOT))));
  }
}
