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

import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.account;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.admissionValidator;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.blockValidator;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.id;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.inBlock;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.input;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.noWits;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.parameterChange;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.proposal;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.proposalWithAnchor;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.proposing;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovStateChecks;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * NDC-3 (vector 00149): a proposal's {@code prevActionId} must be the enacted root of its own
 * lineage, or an action of that lineage already in its forest (tabled, or proposed earlier in the
 * same transaction).
 *
 * <p>cardano-ledger {@code a8202cd7f3}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Proposals.hs:297-333} ({@code
 * proposalsAddAction}; byte-identical in {@code cardano-ledger-conway-1.22.1.0}), raised at {@code
 * Rules/Gov.hs:564-566} ({@code :576-578}) as {@code InvalidPrevGovActionId proposal} (GOV Sum 8).
 * The purposes are {@code Procedures.hs:852-860} ({@code :782-790}): parameter change, hard fork,
 * committee (no-confidence and update-committee together) and constitution; treasury withdrawals
 * and info actions have no parent.
 *
 * <p>Bean's {@code GovStateChecks.invalidPrevActionIds} accepted <em>any</em> tabled id as a parent
 * and had no caller, so a parameter change chained on a tabled constitution (00149) was admitted.
 * It now binds at admission and is counted on the block path as {@link
 * MonitoredRule#GOV_PREV_ACTION}.
 */
final class Regression_ndc3_prev_action_must_chain_in_its_own_purpose {

  private static final GovActionId TABLED_CONSTITUTION = new GovActionId(id(0x71), 0);
  private static final GovActionId TABLED_PARAMETER_CHANGE = new GovActionId(id(0x72), 0);
  private static final GovActionId ROOT = new GovActionId(id(0x73), 0);

  private static final byte[] RETURN_ACCOUNT = account(0x60);

  private static GovState tabled() {
    return GovState.seeded(
        Map.of(
            TABLED_CONSTITUTION,
            proposal(RETURN_ACCOUNT, new GovAction.NewConstitution(Optional.empty())),
            TABLED_PARAMETER_CHANGE,
            proposal(RETURN_ACCOUNT, parameterChange(Optional.empty(), Optional.empty()))),
        Map.of());
  }

  /** All roots genesis, except the parameter-change root, which {@link #ROOT} names. */
  private static LedgerValidator.EnactedGovView roots() {
    return new LedgerValidator.EnactedGovView(
        new GovStateChecks.PrevRoots(
            Optional.of(ROOT), Optional.empty(), Optional.empty(), Optional.empty()),
        Optional.empty());
  }

  private static LedgerValidator admission(LedgerValidator.EnactedGovView view) {
    LedgerValidator v = admissionValidator(input(1));
    v.setGovState(tabled());
    v.setEnactedGovView(view);
    return v;
  }

  /**
   * As {@link #admission}, with the tabled set declared authoritative ({@code requireGovState}).
   */
  private static LedgerValidator authoritativeAdmission(LedgerValidator.EnactedGovView view) {
    LedgerValidator v = admission(view);
    v.requireGovState();
    return v;
  }

  private static ValidationException refusal(LedgerValidator v, Transaction tx) {
    return assertThrows(ValidationException.class, () -> v.applyTransaction(tx, noWits()));
  }

  // ---- (-) ---------------------------------------------------------------------------------

  /** (-) 00149: a parameter change whose parent is a tabled constitution. */
  @Test
  void aParentOfAnotherPurposeIsRefused() {
    Transaction tx =
        proposing(
            1,
            input(1),
            proposalWithAnchor(
                RETURN_ACCOUNT,
                parameterChange(Optional.of(TABLED_CONSTITUTION), Optional.empty())));

    ValidationException refused = refusal(admission(roots()), tx);

    ConwayApplyTxErr.InvalidPrevGovActionId err =
        assertInstanceOf(
            ConwayApplyTxErr.InvalidPrevGovActionId.class, refused.structuredError().orElseThrow());
    assertEquals(0, err.govActionType(), "ParameterChange is wire action 0");
    assertEquals("https://a.example", err.anchorUrl());
    assertTrue(refused.getMessage().contains("another lineage"), refused.getMessage());
  }

  /** (-) The same refusal does not need the roots: no action is in two lineages. */
  @Test
  void aParentOfAnotherPurposeIsRefusedWhateverTheRoots() {
    Transaction tx =
        proposing(
            1,
            input(1),
            proposalWithAnchor(
                RETURN_ACCOUNT,
                parameterChange(Optional.of(TABLED_CONSTITUTION), Optional.empty())));

    assertInstanceOf(
        ConwayApplyTxErr.InvalidPrevGovActionId.class,
        refusal(admission(null), tx).structuredError().orElseThrow());
  }

  /** (-) A parent that is neither the root nor tabled, with the roots known. */
  @Test
  void aParentThatIsNeitherRootNorTabledIsRefusedWhenTheRootsAreKnown() {
    GovActionId nowhere = new GovActionId(id(0x74), 0);
    Transaction tx =
        proposing(
            1,
            input(1),
            proposalWithAnchor(
                RETURN_ACCOUNT, parameterChange(Optional.of(nowhere), Optional.empty())));

    assertInstanceOf(
        ConwayApplyTxErr.InvalidPrevGovActionId.class,
        refusal(authoritativeAdmission(roots()), tx).structuredError().orElseThrow());
  }

  /**
   * (-) Owner flip (2026-11-14, G1 follow-up): an admission validator treats the governance state
   * it holds as the tabled set (as G2 does for vote targets), so the same untabled parent is
   * refused without {@code requireGovState}. It was admitted and forged before, and upstream
   * refuses it. Chain data still does not judge it ({@link
   * #chainDataWithUnknownRootsAndAnUntabledParentIsNotJudged}).
   */
  @Test
  void anUntabledParentIsRefusedAtAdmissionWithoutTheAuthoritativeFlag() {
    GovActionId nowhere = new GovActionId(id(0x74), 0);
    Transaction tx =
        proposing(
            1,
            input(1),
            proposalWithAnchor(
                RETURN_ACCOUNT, parameterChange(Optional.of(nowhere), Optional.empty())));

    assertInstanceOf(
        ConwayApplyTxErr.InvalidPrevGovActionId.class,
        refusal(admission(roots()), tx).structuredError().orElseThrow());
  }

  /**
   * (-) A proposal behind one that already fails was never reached by upstream's fold, so it is
   * neither a pass nor a divergence: the block path counts the transaction once.
   */
  @Test
  void aProposalBehindAFailingOneIsNotJudgedOnTheBlockPath() {
    Transaction tx =
        proposing(
            1,
            input(1),
            proposalWithAnchor(
                RETURN_ACCOUNT,
                parameterChange(Optional.of(TABLED_CONSTITUTION), Optional.empty())),
            proposalWithAnchor(
                RETURN_ACCOUNT,
                parameterChange(Optional.of(TABLED_CONSTITUTION), Optional.empty())));

    LedgerValidator counting = blockValidator(input(1));
    counting.setGovState(tabled());
    counting.setEnactedGovView(roots());
    // Enforced by default since 2026-11-14 (GOV_PREV_ACTION flip): the count-only arm is the
    // kill-switch.
    counting.setBlockEnforce(MonitoredRule.GOV_PREV_ACTION, false);
    counting.beginBlock();
    assertDoesNotThrow(() -> counting.applyBlockTransaction(inBlock(tx), 10));
    assertEquals(1, counting.monitoredDivergenceCount(MonitoredRule.GOV_PREV_ACTION));
    assertEquals(
        1,
        counting.monitoredJudged(MonitoredRule.GOV_PREV_ACTION),
        "the second proposal was not reached, so it is not a spurious pass");
  }

  /** (-) After a root was enacted, an empty parent no longer chains (00150's shape). */
  @Test
  void anEmptyParentAfterARootWasEnactedIsRefused() {
    Transaction tx =
        proposing(
            1,
            input(1),
            proposalWithAnchor(
                RETURN_ACCOUNT, parameterChange(Optional.empty(), Optional.empty())));

    assertInstanceOf(
        ConwayApplyTxErr.InvalidPrevGovActionId.class,
        refusal(admission(roots()), tx).structuredError().orElseThrow());
  }

  /** (-) The wire tag names the action kind: no-confidence is 3, not the committee lineage's. */
  @Test
  void theRefusalNamesTheWireTagOfTheActionKind() {
    Transaction tx =
        proposing(
            1,
            input(1),
            proposalWithAnchor(RETURN_ACCOUNT, new GovAction.NoConfidence(Optional.of(ROOT))));

    ConwayApplyTxErr.InvalidPrevGovActionId err =
        (ConwayApplyTxErr.InvalidPrevGovActionId)
            refusal(authoritativeAdmission(roots()), tx).structuredError().orElseThrow();
    assertEquals(3, err.govActionType());
  }

  /** (-) A proposal with no anchor is refused with the text reason alone, never invented bytes. */
  @Test
  void aHandBuiltProposalWithoutAnAnchorIsRefusedWithTheReasonOnly() {
    Transaction tx =
        proposing(
            1,
            input(1),
            proposal(
                RETURN_ACCOUNT,
                parameterChange(Optional.of(TABLED_CONSTITUTION), Optional.empty())));

    ValidationException refused = refusal(admission(roots()), tx);

    assertTrue(refused.structuredError().isEmpty());
    assertTrue(refused.getMessage().contains("InvalidPrevGovActionId"), refused.getMessage());
  }

  /** (-) An earlier proposal of the transaction is a parent only within its own lineage. */
  @Test
  void anEarlierProposalOfAnotherPurposeInTheSameTransactionIsNotAParent() {
    GovActionId first = new GovActionId(id(2), 0);
    Transaction tx =
        proposing(
            2,
            input(1),
            proposalWithAnchor(RETURN_ACCOUNT, new GovAction.NewConstitution(Optional.empty())),
            proposalWithAnchor(
                RETURN_ACCOUNT, parameterChange(Optional.of(first), Optional.empty())));

    assertInstanceOf(
        ConwayApplyTxErr.InvalidPrevGovActionId.class,
        refusal(admission(roots()), tx).structuredError().orElseThrow());
  }

  // ---- (+) ---------------------------------------------------------------------------------

  /** (+) The parent is the enacted root of the lineage. */
  @Test
  void theEnactedRootIsAParent() {
    LedgerValidator v = admission(roots());
    assertDoesNotThrow(
        () ->
            v.applyTransaction(
                proposing(
                    1,
                    input(1),
                    proposal(RETURN_ACCOUNT, parameterChange(Optional.of(ROOT), Optional.empty()))),
                noWits()));
    assertEquals(1, v.monitoredJudged(MonitoredRule.GOV_PREV_ACTION));
  }

  /** (+) Genesis: no root was enacted for the lineage and the proposal names no parent. */
  @Test
  void aGenesisParentChainsFromAGenesisRoot() {
    LedgerValidator v = admission(roots());
    assertDoesNotThrow(
        () ->
            v.applyTransaction(
                proposing(
                    1,
                    input(1),
                    proposal(RETURN_ACCOUNT, new GovAction.NewConstitution(Optional.empty()))),
                noWits()));
  }

  /** (+) A tabled action of the same lineage. */
  @Test
  void aTabledActionOfTheSameLineageIsAParent() {
    LedgerValidator v = admission(roots());
    assertDoesNotThrow(
        () ->
            v.applyTransaction(
                proposing(
                    1,
                    input(1),
                    proposal(
                        RETURN_ACCOUNT,
                        parameterChange(Optional.of(TABLED_PARAMETER_CHANGE), Optional.empty()))),
                noWits()));
  }

  /** (+) An earlier proposal of the same transaction, in the same lineage. */
  @Test
  void anEarlierProposalOfTheSameLineageInTheSameTransactionIsAParent() {
    GovActionId first = new GovActionId(id(2), 0);
    Transaction tx =
        proposing(
            2,
            input(1),
            proposal(RETURN_ACCOUNT, parameterChange(Optional.of(ROOT), Optional.empty())),
            proposal(RETURN_ACCOUNT, parameterChange(Optional.of(first), Optional.empty())));

    assertDoesNotThrow(() -> admission(roots()).applyTransaction(tx, noWits()));
  }

  /** (+) The committee lineage holds both kinds of action. */
  @Test
  void anUpdateCommitteeMayFollowANoConfidence() {
    GovActionId noConfidence = new GovActionId(id(0x75), 0);
    LedgerValidator v = admissionValidator(input(1));
    v.setGovState(
        GovState.seeded(
            Map.of(
                noConfidence,
                proposal(RETURN_ACCOUNT, new GovAction.NoConfidence(Optional.empty()))),
            Map.of()));
    v.setEnactedGovView(roots());

    assertDoesNotThrow(
        () ->
            v.applyTransaction(
                proposing(
                    1,
                    input(1),
                    proposal(
                        RETURN_ACCOUNT, new GovAction.UpdateCommittee(Optional.of(noConfidence)))),
                noWits()));
  }

  /**
   * (-) Owner flip (2026-11-14, G1 follow-up): roots unknown and a parent that could be the root
   * cannot be judged, so an admission validator refuses rather than admit and forge it.
   */
  @Test
  void unknownRootsAndAnUntabledParentAreRefusedAtAdmission() {
    ValidationException refused =
        refusal(
            admission(null),
            proposing(
                1,
                input(1),
                proposal(
                    RETURN_ACCOUNT,
                    parameterChange(Optional.of(new GovActionId(id(0x76), 0)), Optional.empty()))));
    assertTrue(
        refused.getMessage().contains("InvalidPrevGovActionId cannot be checked"),
        refused.getMessage());
  }

  /** (+) Chain data with roots unknown and an untabled parent: not judged, not refused. */
  @Test
  void chainDataWithUnknownRootsAndAnUntabledParentIsNotJudged() {
    LedgerValidator v = blockValidator(input(1));
    v.setGovState(tabled());
    assertDoesNotThrow(
        () ->
            v.applyTransaction(
                proposing(
                    1,
                    input(1),
                    proposal(
                        RETURN_ACCOUNT,
                        parameterChange(
                            Optional.of(new GovActionId(id(0x76), 0)), Optional.empty()))),
                noWits()));
    assertEquals(0, v.monitoredJudged(MonitoredRule.GOV_PREV_ACTION));
  }

  /** (+) Treasury withdrawals and info actions have no parent: never refused. */
  @Test
  void actionsWithoutAParentAreNeverRefused() {
    LedgerValidator v = admission(roots());
    assertDoesNotThrow(
        () ->
            v.applyTransaction(
                proposing(1, input(1), proposal(RETURN_ACCOUNT, new GovAction.InfoAction())),
                noWits()));
    assertEquals(0, v.monitoredJudged(MonitoredRule.GOV_PREV_ACTION));
  }

  /**
   * (-) Owner flip (2026-11-14, G1 follow-up): without a governance state an admission validator
   * cannot judge the parent and refuses the proposal.
   */
  @Test
  void anAdmissionValidatorWithNoGovernanceStateRefuses() {
    LedgerValidator v = admissionValidator(input(1));
    v.setEnactedGovView(roots());
    ValidationException refused =
        refusal(
            v,
            proposing(
                1,
                input(1),
                proposal(
                    RETURN_ACCOUNT,
                    parameterChange(Optional.of(TABLED_CONSTITUTION), Optional.empty()))));
    assertTrue(refused.getMessage().contains("governance state unknown"), refused.getMessage());
  }

  /** (+) A validator not armed for the registration rules (chain data) does not judge. */
  @Test
  void anUnarmedValidatorDoesNotJudgeAtAdmission() {
    LedgerValidator v = blockValidator(input(1));
    v.setGovState(tabled());
    v.setEnactedGovView(roots());
    assertDoesNotThrow(
        () ->
            v.applyTransaction(
                proposing(
                    1,
                    input(1),
                    proposal(
                        RETURN_ACCOUNT,
                        parameterChange(Optional.of(TABLED_CONSTITUTION), Optional.empty()))),
                noWits()));
  }

  // ---- the block path ----------------------------------------------------------------------

  /**
   * With the kill-switch the block path counts the refusal as GOV_PREV_ACTION and applies the
   * transaction; by default (the 2026-11-14 flip) it refuses it.
   */
  @Test
  void theBlockPathCountsTheProposalAndEnforcesItOnlyWhenTheRuleIsOn() {
    Transaction tx =
        proposing(
            1,
            input(1),
            proposalWithAnchor(
                RETURN_ACCOUNT,
                parameterChange(Optional.of(TABLED_CONSTITUTION), Optional.empty())));

    LedgerValidator counting = blockValidator(input(1));
    counting.setGovState(tabled());
    counting.setEnactedGovView(roots());
    // Enforced by default since 2026-11-14 (GOV_PREV_ACTION flip): the count-only arm is the
    // kill-switch.
    counting.setBlockEnforce(MonitoredRule.GOV_PREV_ACTION, false);
    counting.beginBlock();
    assertDoesNotThrow(() -> counting.applyBlockTransaction(inBlock(tx), 10));
    assertEquals(1, counting.monitoredDivergenceCount(MonitoredRule.GOV_PREV_ACTION));
    assertEquals(1, counting.monitoredJudged(MonitoredRule.GOV_PREV_ACTION));

    LedgerValidator enforcing = blockValidator(input(1));
    enforcing.setGovState(tabled());
    enforcing.setEnactedGovView(roots());
    enforcing.beginBlock(); // the default enforces
    ValidationException refused =
        assertThrows(
            ValidationException.class, () -> enforcing.applyBlockTransaction(inBlock(tx), 10));
    assertInstanceOf(
        ConwayApplyTxErr.InvalidPrevGovActionId.class, refused.structuredError().orElseThrow());
  }
}
