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

import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.HOT;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.HOT_OTHER;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.MEMBER;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.armed;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.certState;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.committee;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.gov;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.hotKey;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.refusal;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.structuredRefusal;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.tx;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.votes;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.withVotes;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * NDC-4 (committee): GOV {@code VotersDoNotExist} (Sum 14) for a committee voter. A hot credential
 * is known iff it is one of the non-resigned hot credentials of the committee state, elected or
 * not, as this transaction's own tag-14/15 certificates leave it.
 *
 * <p>cardano-ledger {@code a8202cd7f3} {@code Conway/Rules/Gov.hs:474, 593-604} (the relays' {@code
 * cardano-ledger-conway-1.22.1.0}: {@code :485, 605-616}), the state being the one CERTS left
 * ({@code Rules/Ledger.hs:410-433}):
 *
 * <pre>{@code
 * knownCommitteeMembers = authorizedHotCommitteeCredentials committeeState
 * internVoter = \case CommitteeVoter hotCred -> CommitteeVoter <$> internSet hotCred knownCommitteeMembers
 * failOnNonEmpty unknownVoters (injectFailure . VotersDoNotExist)
 * }</pre>
 *
 * Fixtures 00161-00165, 00169, 00170. They run at protocol major 10, where the elected-voter rule
 * of GOV does not exist yet; the ledger's structured failure is what a mempool reports, and the
 * mempool's own text policy comes after it.
 */
final class Regression_ndc4_committee_voters_judged_at_the_tip {

  private static final int PV10 = 10;

  private static ConstitutionalCommitteeState authorised() {
    return committee(Map.of(MEMBER, Optional.of(HOT)), MEMBER);
  }

  private static LedgerValidator validator(ConstitutionalCommitteeState committee) {
    return armed(certState(committee), gov(), PV10, true);
  }

  /**
   * RV1: hot keys the test key ring owns. A followed block's vote carries its voter's signature
   * (Conway/UTxO.hs:182-195), so the block-path cases vote with these.
   */
  private static final Credential SIGNING_HOT =
      Credential.keyHash(com.zw3rk.bean.ledger.conway.MempoolTxs.keyHash(0x11));

  private static final Credential SIGNING_HOT_OTHER =
      Credential.keyHash(com.zw3rk.bean.ledger.conway.MempoolTxs.keyHash(0x12));

  // ---- (+) the valid neighbours ---------------------------------------------------------------

  /** (+) An elected member's authorised hot credential votes. */
  @Test
  void anAuthorisedHotCredentialMayVote() {
    assertEquals(
        Optional.empty(), structuredRefusal(validator(authorised()), withVotes(1, hotKey(HOT))));
  }

  /** (+) CERTS runs before GOV: a hot credential authorised in the same transaction may vote. */
  @Test
  void aHotCredentialAuthorisedEarlierInTheSameTransactionMayVote() {
    ConstitutionalCommitteeState none = committee(Map.of(), MEMBER);
    // At major 10 the mempool's own policy judges the ledger state BEFORE the transaction, so
    // this shape is a text refusal there; the LEDGER rule (the block path) accepts it.
    LedgerValidator blockPath = Ndc4CommitteeFixture.validator(certState(none), gov(), PV10);
    blockPath.beginBlock();
    blockPath.applyBlockTransaction(
        Ndc4CommitteeFixture.inBlock(
            tx(
                2,
                Ndc4CommitteeFixture.certs(new Cert.AuthHotCommittee(MEMBER, SIGNING_HOT)),
                votes(hotKey(SIGNING_HOT)))));
    assertEquals(
        0,
        blockPath.monitoredDivergenceCount(
            com.zw3rk.bean.ledger.conway.MonitoredRule.COMMITTEE_VOTERS));
    assertEquals(
        1,
        blockPath.monitoredJudged(
            com.zw3rk.bean.ledger.conway.MonitoredRule.COMMITTEE_VOTERS));
  }

  /** (+) An unelected but authorised hot credential still EXISTS (the pv 11 rule is another). */
  @Test
  void anAuthorisedHotCredentialOfAnUnelectedMemberExists() {
    Credential unelected = Credential.keyHash(Ndc4CommitteeFixture.filled(28, 0x09));
    ConstitutionalCommitteeState c =
        committee(Map.of(unelected, Optional.of(SIGNING_HOT_OTHER)), MEMBER);
    LedgerValidator blockPath = Ndc4CommitteeFixture.validator(certState(c), gov(), PV10);
    blockPath.beginBlock();
    blockPath.applyBlockTransaction(
        Ndc4CommitteeFixture.inBlock(withVotes(3, hotKey(SIGNING_HOT_OTHER))));
    assertEquals(
        0,
        blockPath.monitoredDivergenceCount(
            com.zw3rk.bean.ledger.conway.MonitoredRule.COMMITTEE_VOTERS));
  }

  // ---- (-) VotersDoNotExist -------------------------------------------------------------------

  /** (-) 00161: an authoritative EMPTY committee (no fixture committee) has no hot credentials. */
  @Test
  void anEmptyCommitteeHasNoVoters() {
    assertEquals(
        "NoVoter:[0/1111]",
        refusal(validator(ConstitutionalCommitteeState.EMPTY), withVotes(4, hotKey(HOT))));
  }

  /** (-) 00162: a hot credential the member has rotated away from. */
  @Test
  void aRotatedAwayHotCredentialDoesNotExist() {
    ConstitutionalCommitteeState rotated =
        committee(Map.of(MEMBER, Optional.of(HOT_OTHER)), MEMBER);
    assertEquals("NoVoter:[0/1111]", refusal(validator(rotated), withVotes(5, hotKey(HOT))));
  }

  /** (-) 00163: the hot credential of a member that authorised none. */
  @Test
  void theHotCredentialOfAMemberThatAuthorisedNoneDoesNotExist() {
    assertEquals(
        "NoVoter:[0/1111]",
        refusal(validator(committee(Map.of(), MEMBER)), withVotes(6, hotKey(HOT))));
  }

  /** (-) 00164: the member's COLD credential is not its hot one. */
  @Test
  void aColdCredentialIsNotAHotOne() {
    assertEquals(
        "NoVoter:[0/0101]", refusal(validator(authorised()), withVotes(7, hotKey(MEMBER))));
  }

  /** (-) 00165: a hot SCRIPT credential no member authorised (key and script are distinct). */
  @Test
  void aHotScriptCredentialNoMemberAuthorisedDoesNotExist() {
    Credential script = Credential.scriptHash(HOT.hash());
    assertEquals(
        "NoVoter:[1/1111]", refusal(validator(authorised()), withVotes(8, hotKey(script))));
  }

  /** (-) 00169: the hot credential of a member that resigned earlier in the same transaction. */
  @Test
  void aHotCredentialOfAMemberResignedEarlierInTheSameTransactionDoesNotExist() {
    assertEquals(
        "NoVoter:[0/1111]",
        refusal(
            validator(authorised()),
            tx(
                9,
                Ndc4CommitteeFixture.certs(new Cert.ResignColdCommittee(MEMBER)),
                votes(hotKey(HOT)))));
  }

  /** (-) 00170: the hot credential the member rotated away from earlier in the same transaction. */
  @Test
  void aHotCredentialRotatedAwayFromEarlierInTheSameTransactionDoesNotExist() {
    assertEquals(
        "NoVoter:[0/1111]",
        refusal(
            validator(authorised()),
            tx(
                10,
                Ndc4CommitteeFixture.certs(new Cert.AuthHotCommittee(MEMBER, HOT_OTHER)),
                votes(hotKey(HOT)))));
  }

  /** (-) The failure names every unknown voter, once each, in upstream's Set Voter order. */
  @Test
  void theUnknownVotersAreReportedTogetherInSetOrder() {
    Credential scriptHot = Credential.scriptHash(Ndc4CommitteeFixture.filled(28, 0x13));
    // wire order: committee script (tag 1) before committee key (tag 0), by hash within a kind
    assertEquals(
        "NoVoter:[1/1313, 0/1111, 0/1212]",
        refusal(
            validator(committee(Map.of(), MEMBER)),
            withVotes(11, hotKey(HOT_OTHER), hotKey(HOT), hotKey(scriptHot))));
  }

  /** The mempool counts the refusal as the voter rule. */
  @Test
  void theRefusalIsCountedAsTheVoterRegistrationRule() {
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                validator(committee(Map.of(), MEMBER))
                    .requireLevelStateRules(withVotes(12, hotKey(HOT))));
    assertEquals(
        Optional.of(LedgerValidator.RegistrationRule.VOTER_NOT_REGISTERED),
        LedgerValidator.RegistrationRule.of(refused));
  }

  // ---- availability and arming ----------------------------------------------------------------

  /**
   * (+) NDC-B1: an unwired committee neither judges nor refuses a committee voter under
   * requireCertState, at any protocol major (the unelected-voters policy included).
   */
  @Test
  void anUnwiredCommitteeNeitherJudgesNorRefusesACommitteeVoter() {
    for (int major : new int[] {10, PV10 + 1}) {
      LedgerValidator v =
          armed(certState(ConstitutionalCommitteeState.UNKNOWN), gov(), major, true);
      assertEquals(
          Optional.empty(), structuredRefusal(v, withVotes(13, hotKey(HOT))), "major " + major);
    }
  }

  /** (-) ...while a KNOWN committee under the same posture still refuses an unauthorised voter. */
  @Test
  void aKnownCommitteeStillRefusesAnUnauthorisedVoterUnderRequireCertState() {
    LedgerValidator v = armed(certState(committee(Map.of(), MEMBER)), gov(), PV10, true);
    assertEquals("NoVoter:[0/1111]", refusal(v, withVotes(16, hotKey(HOT))));
  }

  /** (+) Without that posture it judges nothing. */
  @Test
  void anUnwiredCommitteeJudgesNothingWithoutRequireCertState() {
    LedgerValidator v = armed(certState(ConstitutionalCommitteeState.UNKNOWN), gov(), PV10, false);
    assertEquals(Optional.empty(), structuredRefusal(v, withVotes(14, hotKey(HOT))));
  }

  /** (+) The DRep arm is unchanged: a DRep voter still reads the DRep registrations only. */
  @Test
  void aDRepVoterIsStillJudgedByTheDRepRule() {
    Governance.Voter drep =
        new Governance.Voter(Governance.Role.DREP_KEY, Ndc4CommitteeFixture.filled(28, 0x44));
    LedgerValidator v = armed(certState(authorised()), gov(), PV10, false);
    v.pinDRepRegistrations(
        new com.zw3rk.bean.ledger.conway.CertState.DRepRegistrations(
            com.zw3rk.bean.ledger.conway.CertState.EMPTY));
    assertEquals("NoVoter:[2/4444]", refusal(v, withVotes(15, drep)));
  }
}
