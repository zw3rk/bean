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
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.inBlock;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.refusal;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.structuredRefusal;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.tx;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.validator;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.votes;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.withVotes;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * NDC-4 (committee): GOV {@code UnelectedCommitteeVoters} (Sum 18), from protocol major 11, and the
 * mempool's text policy below it.
 *
 * <p>cardano-ledger {@code a8202cd7f3} {@code Conway/Rules/Gov.hs:217, 255, 297-298, 478-481,
 * 652-664} (the relays' {@code cardano-ledger-conway-1.22.1.0}: {@code :489-492}), {@code
 * Conway/Era.hs:262-263} ({@code :180-181}: {@code hardforkConwayDisallowUnelectedCommittee
 * FromVoting pv = pvMajor pv > 10}), {@code Governance.hs:581-592}:
 *
 * <pre>{@code
 * authorizedElectedHotCommitteeCredentials committee committeeState = case committee of
 *   SNothing -> Set.empty
 *   SJust elected -> authorizedHotCommitteeCredentials $ CommitteeState $
 *                      csCommitteeCreds committeeState `Map.intersection` committeeMembers elected
 * }</pre>
 *
 * and the mempool's {@code Rules/Mempool.hs:127-141}, which refuses the same set as a {@code
 * ConwayMempoolFailure} text below major 11. Fixture 00171 (a member holding an authorised hot
 * credential but no term).
 */
final class Regression_ndc4_unelected_committee_voters_pv11 {

  /**
   * A cold credential that holds an authorised hot credential but is no member of the committee.
   */
  private static final Credential UNELECTED =
      Credential.keyHash(Ndc4CommitteeFixture.filled(28, 0x09));

  private static ConstitutionalCommitteeState withUnelected() {
    return committee(Map.of(MEMBER, Optional.of(HOT), UNELECTED, Optional.of(HOT_OTHER)), MEMBER);
  }

  /**
   * RV1: hot keys the test key ring owns. A followed block's vote carries its voter's signature
   * (Conway/UTxO.hs:182-195), so the block-path cases vote with these.
   */
  private static final Credential SIGNING_HOT = Credential.keyHash(MempoolTxs.keyHash(0x11));

  private static final Credential SIGNING_HOT_OTHER = Credential.keyHash(MempoolTxs.keyHash(0x12));

  /** {@link #withUnelected()} over {@link #SIGNING_HOT} and {@link #SIGNING_HOT_OTHER}. */
  private static ConstitutionalCommitteeState withUnelectedSigning() {
    return committee(
        Map.of(MEMBER, Optional.of(SIGNING_HOT), UNELECTED, Optional.of(SIGNING_HOT_OTHER)),
        MEMBER);
  }

  // ---- admission at major 11 ------------------------------------------------------------------

  /** (-) 00171: the hot credential of a non-member is refused with the structured Sum 18. */
  @Test
  void anAuthorisedButUnelectedHotCredentialIsRefusedFromMajorEleven() {
    assertEquals(
        "Unelected:[key:1212]",
        refusal(
            armed(certState(withUnelected()), gov(), 11, true), withVotes(1, hotKey(HOT_OTHER))));
  }

  /** (+) The elected member's hot credential votes at major 11. */
  @Test
  void anElectedMembersHotCredentialMayVoteAtMajorEleven() {
    assertEquals(
        Optional.empty(),
        structuredRefusal(
            armed(certState(withUnelected()), gov(), 11, true), withVotes(2, hotKey(HOT))));
  }

  /**
   * (-) Sum 18 comes BEFORE VotersDoNotExist: a hot credential nobody authorised is also not
   * elected, and upstream's GOV reports the elected-voter failure first.
   */
  @Test
  void theUnelectedFailureComesBeforeVotersDoNotExist() {
    assertEquals(
        "Unelected:[key:1111]",
        refusal(
            armed(certState(committee(Map.of(), MEMBER)), gov(), 11, true),
            withVotes(3, hotKey(HOT))));
  }

  /** (+) GOV reads the state CERTS left: a hot credential authorised in this transaction counts. */
  @Test
  void aHotCredentialAuthorisedInTheSameTransactionIsElectedAtMajorEleven() {
    assertEquals(
        Optional.empty(),
        structuredRefusal(
            armed(certState(committee(Map.of(), MEMBER)), gov(), 11, true),
            tx(
                4,
                Ndc4CommitteeFixture.certs(new Cert.AuthHotCommittee(MEMBER, HOT)),
                votes(hotKey(HOT)))));
  }

  /** (-) ...and one that the same transaction's resignation removes does not. */
  @Test
  void aHotCredentialOfAMemberResignedInTheSameTransactionIsUnelectedAtMajorEleven() {
    assertEquals(
        "Unelected:[key:1111]",
        refusal(
            armed(certState(committee(Map.of(MEMBER, Optional.of(HOT)), MEMBER)), gov(), 11, true),
            tx(
                5,
                Ndc4CommitteeFixture.certs(new Cert.ResignColdCommittee(MEMBER)),
                votes(hotKey(HOT)))));
  }

  /** (-) The set is reported once per credential, a script before a key hash. */
  @Test
  void theUnelectedCredentialsAreReportedOnceInSetOrder() {
    Credential scriptHot = Credential.scriptHash(Ndc4CommitteeFixture.filled(28, 0x13));
    assertEquals(
        "Unelected:[script:1313, key:1111, key:1212]",
        refusal(
            armed(certState(ConstitutionalCommitteeState.EMPTY), gov(), 11, true),
            withVotes(6, hotKey(HOT_OTHER), hotKey(HOT), hotKey(scriptHot))));
  }

  /** The mempool counts the refusal under its own registration rule. */
  @Test
  void theRefusalIsCountedAsTheUnelectedVoterRule() {
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                armed(certState(withUnelected()), gov(), 11, true)
                    .requireLevelStateRules(withVotes(7, hotKey(HOT_OTHER))));
    assertEquals(
        Optional.of(LedgerValidator.RegistrationRule.COMMITTEE_VOTER_UNELECTED),
        LedgerValidator.RegistrationRule.of(refused));
  }

  // ---- admission at major 10 ------------------------------------------------------------------

  /**
   * (-) NDC-B5: below major 11 the MEMPOOL rule refuses the same voter as a {@code
   * ConwayMempoolFailure} (LEDGER Sum 7, upstream's {@code Text}), which a LEDGER-semantics
   * consumer recognises by its structured error and drops. Both upstream {@code applyTx} revisions
   * run it (a8202cd7f3 {@code Rules/Mempool.hs:126-140}; the relays' tag {@code :120-134}).
   */
  @Test
  void belowMajorElevenTheMempoolRefusesWithAMempoolFailure() {
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                armed(certState(withUnelected()), gov(), 10, true)
                    .requireLevelStateRules(withVotes(8, hotKey(HOT_OTHER))));
    assertTrue(
        refused
            .getMessage()
            .startsWith("Unelected committee members are not allowed to cast votes"),
        refused.getMessage());
    ConwayApplyTxErr.MempoolFailure failure =
        (ConwayApplyTxErr.MempoolFailure) refused.structuredError().orElseThrow();
    assertTrue(failure.isUnelectedVotersPolicy(), failure.text());
    assertTrue(failure.text().startsWith(ConwayApplyTxErr.MempoolFailure.UNELECTED_VOTERS_PREFIX));
    assertEquals(
        Optional.of(LedgerValidator.RegistrationRule.COMMITTEE_VOTER_UNELECTED),
        LedgerValidator.RegistrationRule.of(refused));
  }

  /**
   * (+) The refusal is the mempool's alone: the same state and vote at major 11 is the GOV rule's
   * structured {@code UnelectedCommitteeVoters}, never a {@code MempoolFailure}.
   */
  @Test
  void fromMajorElevenTheGovRuleReplacesTheMempoolFailure() {
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                armed(certState(withUnelected()), gov(), 11, true)
                    .requireLevelStateRules(withVotes(30, hotKey(HOT_OTHER))));
    assertTrue(
        refused.structuredError().orElseThrow()
            instanceof ConwayApplyTxErr.UnelectedCommitteeVoters,
        String.valueOf(refused.structuredError()));
  }

  /** (+) Below major 11 the elected member's hot credential votes. */
  @Test
  void belowMajorElevenTheElectedMembersHotCredentialMayVote() {
    assertEquals(
        Optional.empty(),
        structuredRefusal(
            armed(certState(withUnelected()), gov(), 10, true), withVotes(9, hotKey(HOT))));
  }

  /**
   * (-) The mempool's policy judges the ledger state BEFORE the transaction: a hot credential
   * authorised only in this transaction is refused below major 11 and accepted from it.
   */
  @Test
  void belowMajorElevenTheMempoolDoesNotCountTheTransactionsOwnCertificates() {
    LedgerValidator v10 = armed(certState(committee(Map.of(), MEMBER)), gov(), 10, true);
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                v10.requireLevelStateRules(
                    tx(
                        10,
                        Ndc4CommitteeFixture.certs(new Cert.AuthHotCommittee(MEMBER, HOT)),
                        votes(hotKey(HOT)))));
    assertTrue(refused.getMessage().startsWith("Unelected committee members"));
  }

  /** (-) At major 10 the ledger's own failure, when it applies, is the structured one. */
  @Test
  void belowMajorElevenAnUnknownVoterIsReportedAsVotersDoNotExist() {
    assertEquals(
        "NoVoter:[0/1111]",
        refusal(
            armed(certState(committee(Map.of(), MEMBER)), gov(), 10, true),
            withVotes(11, hotKey(HOT))));
  }

  // ---- the followed block ---------------------------------------------------------------------

  /** (+) Major 10 block: nothing is counted for an unelected voter (the rule is the mempool's). */
  @Test
  void aMajorTenBlockIsNotJudgedForUnelectedVoters() {
    LedgerValidator block = validator(certState(withUnelectedSigning()), gov(), 10);
    block.beginBlock();
    assertDoesNotThrow(
        () -> block.applyBlockTransaction(inBlock(withVotes(12, hotKey(SIGNING_HOT_OTHER)))));
    assertEquals(0, block.monitoredDivergenceCount(MonitoredRule.COMMITTEE_VOTERS));
  }

  /** (+) Major 11 block: counted under COMMITTEE_VOTERS, the block still applies. */
  @Test
  void aMajorElevenBlockCountsTheUnelectedVoterAndAppliesIt() {
    LedgerValidator block = validator(certState(withUnelectedSigning()), gov(), 11);
    block.setBlockEnforce(MonitoredRule.COMMITTEE_VOTERS, false);
    block.beginBlock();
    assertDoesNotThrow(
        () -> block.applyBlockTransaction(inBlock(withVotes(13, hotKey(SIGNING_HOT_OTHER)))));
    assertEquals(1, block.monitoredDivergenceCount(MonitoredRule.COMMITTEE_VOTERS));
    assertEquals(1, block.monitoredJudged(MonitoredRule.COMMITTEE_VOTERS));
    assertTrue(
        block
            .monitoredDivergenceDetails(MonitoredRule.COMMITTEE_VOTERS)
            .get(0)
            .contains("UnelectedCommitteeVoters"));
  }

  /** (+) Major 11 block, the elected member votes: judged, no divergence. */
  @Test
  void aMajorElevenBlockJudgesAnElectedVoterWithoutADivergence() {
    LedgerValidator block = validator(certState(withUnelectedSigning()), gov(), 11);
    block.setBlockEnforce(MonitoredRule.COMMITTEE_VOTERS, false);
    block.beginBlock();
    assertDoesNotThrow(
        () -> block.applyBlockTransaction(inBlock(withVotes(14, hotKey(SIGNING_HOT)))));
    assertEquals(0, block.monitoredDivergenceCount(MonitoredRule.COMMITTEE_VOTERS));
    assertEquals(1, block.monitoredJudged(MonitoredRule.COMMITTEE_VOTERS));
  }

  /** (-) With the rule enforced the block is rejected and names the rule. */
  @Test
  void anEnforcedCommitteeVotersRuleRejectsTheBlock() {
    LedgerValidator block = validator(certState(withUnelected()), gov(), 11);
    block.setBlockEnforce(MonitoredRule.COMMITTEE_VOTERS, true);
    block.beginBlock();
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> block.applyBlockTransaction(inBlock(withVotes(15, hotKey(HOT_OTHER)))));
    assertTrue(rejected.structuredError().isPresent());
    assertEquals(Optional.of("COMMITTEE_VOTERS"), block.lastEnforcedBlockRejectionCause());
  }

  /** (+) An unwired committee judges and counts nothing on a block (honestly "not judged"). */
  @Test
  void anUnwiredCommitteeCountsNothingOnABlock() {
    LedgerValidator block = validator(certState(ConstitutionalCommitteeState.UNKNOWN), gov(), 11);
    block.beginBlock();
    assertDoesNotThrow(
        () -> block.applyBlockTransaction(inBlock(withVotes(16, hotKey(SIGNING_HOT_OTHER)))));
    assertEquals(0, block.monitoredJudged(MonitoredRule.COMMITTEE_VOTERS));
    assertEquals(0, block.monitoredDivergenceCount(MonitoredRule.COMMITTEE_VOTERS));
  }
}
