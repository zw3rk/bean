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
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.blockValidator;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.id;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.inBlock;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.input;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.parameterChange;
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
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import com.zw3rk.bean.ledger.conway.Governance.TxGovernance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.RatifyRules;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * {@code GOV_PREV_ACTION} ({@code InvalidPrevGovActionId}, cardano-ledger {@code a8202cd7f3} {@code
 * Conway/Rules/Gov.hs:564-566}) is enforced on the block path by default (owner decision
 * 2026-11-14; Opus review F1 of fr/govaction-cbor: bean adopted a block whose proposal has no
 * parent after a root is enacted, e.g. the hard fork {@code [1, null, [5, 7]]}, which both upstream
 * revisions refuse). It refuses only what it can judge: with the governance state and the enacted
 * roots known; a named parent bean does not hold is counted, never refused; without roots nothing
 * is judged.
 */
final class Regression_govprev_block_path_enforced_where_it_can_judge {

  private static final GovActionId HF_ROOT = new GovActionId(id(0xE1), 0);
  private static final GovActionId PP_ROOT = new GovActionId(id(0xE2), 0);
  private static final GovActionId DANGLING = new GovActionId(id(0xE3), 0);
  private static final GovActionId TABLED_CONSTITUTION = new GovActionId(id(0xE4), 0);

  private static LedgerValidator.EnactedGovView roots() {
    return new LedgerValidator.EnactedGovView(
        new GovStateChecks.PrevRoots(
            Optional.of(PP_ROOT), Optional.of(HF_ROOT), Optional.empty(), Optional.empty()),
        null);
  }

  private static GovState tabled() {
    return GovState.EMPTY.applyTx(
        TABLED_CONSTITUTION.txId(),
        new TxGovernance(
            List.of(
                proposalWithAnchor(account(0x60), new GovAction.NewConstitution(Optional.empty()))),
            Map.of()));
  }

  /** The production block path: required governance state and the enacted roots. */
  private static LedgerValidator chain(LedgerValidator.EnactedGovView view) {
    LedgerValidator v = blockValidator(input(1));
    v.setGovState(tabled());
    v.requireGovState();
    v.setEnactedGovView(view);
    return v;
  }

  private static Transaction proposingWith(GovAction action) {
    return proposing(1, input(1), proposalWithAnchor(account(0x60), action));
  }

  private static GovAction hardFork(Optional<GovActionId> prev) {
    return new GovAction.HardForkInitiation(prev, new ProtocolVersion(5, 7));
  }

  @Test
  void theRuleIsEnforcedByDefault() {
    assertTrue(MonitoredRule.GOV_PREV_ACTION.enforcementConfigured());
  }

  /** (−) F1's block: a hard fork with no parent after the hard-fork root is enacted. */
  @Test
  void aHardForkWithNoParentAfterAnEnactedRootIsRefused() {
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                chain(roots())
                    .applyBlockTransaction(inBlock(proposingWith(hardFork(Optional.empty())))));
    assertInstanceOf(
        ConwayApplyTxErr.InvalidPrevGovActionId.class, refused.structuredError().orElseThrow());
  }

  /** (−) The same for a parameter change, and a parent tabled under another lineage. */
  @Test
  void otherPurposesJudgedAgainstTheRootsOrATabledParentAreRefused() {
    assertThrows(
        ValidationException.class,
        () ->
            chain(roots())
                .applyBlockTransaction(
                    inBlock(proposingWith(parameterChange(Optional.empty(), Optional.empty())))));
    assertThrows(
        ValidationException.class,
        () ->
            chain(roots())
                .applyBlockTransaction(
                    inBlock(
                        proposingWith(
                            parameterChange(Optional.of(TABLED_CONSTITUTION), Optional.empty())))));
  }

  /** (+) Chained on the roots, the proposals are valid. */
  @Test
  void proposalsChainedOnTheRootsAreApplied() {
    assertDoesNotThrow(
        () ->
            chain(roots())
                .applyBlockTransaction(inBlock(proposingWith(hardFork(Optional.of(HF_ROOT))))));
    assertDoesNotThrow(
        () ->
            chain(roots())
                .applyBlockTransaction(
                    inBlock(
                        proposingWith(parameterChange(Optional.of(PP_ROOT), Optional.empty())))));
  }

  /**
   * (+) A named parent bean does not hold: the verdict rests on bean's tabled set being complete,
   * so it is counted and logged, never refused.
   */
  @Test
  void aDanglingNamedParentIsCountedNotRefused() {
    LedgerValidator v = chain(roots());
    assertDoesNotThrow(
        () -> v.applyBlockTransaction(inBlock(proposingWith(hardFork(Optional.of(DANGLING))))));
    assertEquals(1, v.monitoredDivergenceCount(MonitoredRule.GOV_PREV_ACTION));
  }

  /** (+) Without the enacted roots nothing is judged (a leg across a boundary, a stale chain). */
  @Test
  void withoutTheRootsNothingIsRefused() {
    LedgerValidator v = chain(null);
    assertDoesNotThrow(
        () -> v.applyBlockTransaction(inBlock(proposingWith(hardFork(Optional.empty())))));
    assertEquals(0, v.monitoredDivergenceCount(MonitoredRule.GOV_PREV_ACTION));
  }

  /**
   * R1, provenance: a hard-fork root only bean's own RATIFY tally vouches for. (+) The block path
   * counts "no parent beside it" instead of refusing it (a wrong tally must not stall the follower
   * on canonical blocks); (−) a purpose whose root is exact is still refused; (−) admission is
   * strict whatever the provenance.
   */
  @Test
  void noParentBesideAnOwnTallyRootIsCountedOnTheBlockPathAndRefusedAtAdmission() {
    LedgerValidator.EnactedGovView ownHardFork =
        new LedgerValidator.EnactedGovView(
            roots().roots(), null, java.util.Set.of(RatifyRules.Purpose.HARD_FORK));

    LedgerValidator v = chain(ownHardFork);
    assertDoesNotThrow(
        () -> v.applyBlockTransaction(inBlock(proposingWith(hardFork(Optional.empty())))));
    assertEquals(1, v.monitoredDivergenceCount(MonitoredRule.GOV_PREV_ACTION));

    assertThrows(
        ValidationException.class,
        () ->
            chain(ownHardFork)
                .applyBlockTransaction(
                    inBlock(proposingWith(parameterChange(Optional.empty(), Optional.empty())))),
        "the parameter-change root is exact");

    LedgerValidator admission = NdcGovFixtures.admissionValidator(input(1));
    admission.setGovState(tabled());
    admission.setEnactedGovView(ownHardFork);
    assertThrows(
        ValidationException.class,
        () ->
            admission.applyTransaction(
                proposingWith(hardFork(Optional.empty())), NdcGovFixtures.noWits()));
  }

  /** (+) The kill-switch: not enforced, the same block is counted and applied. */
  @Test
  void theKillSwitchCountsInsteadOfRefusing() {
    LedgerValidator v = chain(roots());
    v.setBlockEnforce(MonitoredRule.GOV_PREV_ACTION, false);
    assertDoesNotThrow(
        () -> v.applyBlockTransaction(inBlock(proposingWith(hardFork(Optional.empty())))));
    assertEquals(1, v.monitoredDivergenceCount(MonitoredRule.GOV_PREV_ACTION));
  }
}
