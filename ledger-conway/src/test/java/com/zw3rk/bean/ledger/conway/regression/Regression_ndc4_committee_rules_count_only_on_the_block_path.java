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
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.certState;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.committee;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.gov;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.inBlock;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.validator;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.withCerts;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * NDC-4 (committee): the GOVCERT committee rules on a FOLLOWED block are counted, not enforced, by
 * default ({@link MonitoredRule#COMMITTEE_CERTS}); a canonical block must never be rejected over a
 * gap in bean's own committee record. The rule text is {@code
 * Regression_ndc4_committee_certificates_judged_at_the_tip}'s.
 */
final class Regression_ndc4_committee_rules_count_only_on_the_block_path {

  private static LedgerValidator block(ConstitutionalCommitteeState committee) {
    LedgerValidator validator = validator(certState(committee), gov(CANDIDATE), 11);
    validator.setBlockEnforce(MonitoredRule.COMMITTEE_CERTS, false);
    validator.beginBlock();
    return validator;
  }

  private static void apply(LedgerValidator validator, Transaction tx) {
    validator.applyBlockTransaction(inBlock(tx));
  }

  private static ConstitutionalCommitteeState member() {
    return committee(Map.of(), MEMBER);
  }

  @Test
  void aKnownMembersAuthorisationIsJudgedWithoutADivergence() {
    LedgerValidator v = block(member());
    assertDoesNotThrow(() -> apply(v, withCerts(1, new Cert.AuthHotCommittee(MEMBER, HOT))));
    assertEquals(1, v.monitoredJudged(MonitoredRule.COMMITTEE_CERTS));
    assertEquals(0, v.monitoredDivergenceCount(MonitoredRule.COMMITTEE_CERTS));
  }

  @Test
  void aPotentialFutureMembersAuthorisationIsJudgedWithoutADivergence() {
    LedgerValidator v = block(member());
    assertDoesNotThrow(() -> apply(v, withCerts(2, new Cert.AuthHotCommittee(CANDIDATE, HOT))));
    assertEquals(0, v.monitoredDivergenceCount(MonitoredRule.COMMITTEE_CERTS));
  }

  /** (-) An unknown cold credential is counted and the block still applies. */
  @Test
  void anUnknownColdCredentialIsCountedAndApplied() {
    LedgerValidator v = block(member());
    assertDoesNotThrow(() -> apply(v, withCerts(3, new Cert.AuthHotCommittee(STRANGER, HOT))));
    assertEquals(1, v.monitoredJudged(MonitoredRule.COMMITTEE_CERTS));
    assertEquals(1, v.monitoredDivergenceCount(MonitoredRule.COMMITTEE_CERTS));
    assertTrue(
        v.monitoredDivergenceDetails(MonitoredRule.COMMITTEE_CERTS).get(0).contains("IsUnknown"));
  }

  /** (-) A resigned member's re-authorisation is counted as PreviouslyResigned. */
  @Test
  void aResignedMembersReauthorisationIsCounted() {
    LedgerValidator v = block(committee(Map.of(MEMBER, Optional.empty()), MEMBER));
    assertDoesNotThrow(() -> apply(v, withCerts(4, new Cert.AuthHotCommittee(MEMBER, HOT))));
    assertEquals(1, v.monitoredDivergenceCount(MonitoredRule.COMMITTEE_CERTS));
    assertTrue(
        v.monitoredDivergenceDetails(MonitoredRule.COMMITTEE_CERTS)
            .get(0)
            .contains("PreviouslyResigned"));
  }

  /**
   * (-) Intra-block order: the certificate state advances after each applied transaction, so a
   * resignation in an earlier transaction of the block is seen by a later authorisation.
   */
  @Test
  void aResignationEarlierInTheBlockIsSeenByALaterAuthorisation() {
    LedgerValidator v = block(member());
    assertDoesNotThrow(() -> apply(v, withCerts(5, new Cert.ResignColdCommittee(MEMBER))));
    assertEquals(0, v.monitoredDivergenceCount(MonitoredRule.COMMITTEE_CERTS));
    assertDoesNotThrow(
        () ->
            apply(
                v,
                Ndc4CommitteeFixture.withCertsOver(
                    6, Ndc4CommitteeFixture.outputOf(5), new Cert.AuthHotCommittee(MEMBER, HOT))));
    assertEquals(1, v.monitoredDivergenceCount(MonitoredRule.COMMITTEE_CERTS));
  }

  /** (-) With the rule enforced the block is rejected and the cause names the rule. */
  @Test
  void anEnforcedRuleRejectsTheBlock() {
    LedgerValidator v = block(member());
    v.setBlockEnforce(MonitoredRule.COMMITTEE_CERTS, true);
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> apply(v, withCerts(7, new Cert.AuthHotCommittee(STRANGER, HOT))));
    assertTrue(rejected.structuredError().isPresent());
    assertEquals(Optional.of("COMMITTEE_CERTS"), v.lastEnforcedBlockRejectionCause());
  }

  /** (+) An unwired committee: nothing judged, nothing counted, the block applies. */
  @Test
  void anUnwiredCommitteeIsNotJudged() {
    LedgerValidator v = block(ConstitutionalCommitteeState.UNKNOWN);
    assertDoesNotThrow(() -> apply(v, withCerts(8, new Cert.AuthHotCommittee(STRANGER, HOT))));
    assertEquals(0, v.monitoredJudged(MonitoredRule.COMMITTEE_CERTS));
    assertEquals(0, v.monitoredDivergenceCount(MonitoredRule.COMMITTEE_CERTS));
  }

  /** The rules are not in the default-enforced set: a canonical block is never rejected by them. */
  @Test
  void theCommitteeRulesAreNotEnforcedByDefault() {
    assertEquals(false, MonitoredRule.COMMITTEE_CERTS.isEnforced());
    assertEquals(false, MonitoredRule.COMMITTEE_VOTERS.isEnforced());
  }

  /** A chain-invalid transaction runs no CERTS, so no committee certificate is judged. */
  @Test
  void aChainInvalidTransactionIsNotJudged() {
    LedgerValidator v = block(member());
    Transaction tx = withCerts(9, new Cert.AuthHotCommittee(STRANGER, HOT));
    ConwayBlockBody.BlockTransaction invalid =
        new ConwayBlockBody.BlockTransaction(
            tx,
            Ndc4CommitteeFixture.filled(10, 0),
            new com.zw3rk.bean.ledger.conway.WitnessSet(java.util.List.of()),
            Ndc4CommitteeFixture.filled(10, 0),
            null,
            false);
    try {
      v.applyBlockTransaction(invalid);
    } catch (ValidationException unrelated) {
      // The chain-invalid arm has its own rules (collateral); this test asks only about ours.
    }
    assertEquals(0, v.monitoredJudged(MonitoredRule.COMMITTEE_CERTS));
  }
}
