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

import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.DREP;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.POOL;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.STAKE;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.blockTx;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.delegateBoth;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.delegateDRep;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.drepCred;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.held;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.input;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.noWits;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.regDRep;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.tx;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.unregDRep;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.Tip;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * NDC-4 DELEG: a vote delegation to a DRep that is not registered is refused with {@code
 * DelegateeDRepNotRegisteredDELEG} (DELEG Sum 5, wire {@code [5, Credential]}), except {@code
 * DRepAlwaysAbstain} and {@code DRepAlwaysNoConfidence}, and except in the Conway bootstrap phase
 * (protocol major 9).
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, {@code Conway/Rules/Deleg.hs:223-229}: {@code
 * unless (hardforkConwayBootstrapPhase (pp ^. ppProtocolVersionL)) $ targetDRep `Map.member` dReps
 * ?! DelegateeDRepNotRegisteredDELEG targetDRep}; the relays' {@code
 * cardano-ledger-conway-1.22.1.0}: {@code :223-229}, with {@code hardforkConwayBootstrapPhase} at
 * {@code Era.hs:175-176} (the pin: {@code Era.hs:257-258}, {@code pvMajor == 9}). Dijkstra pin
 * {@code d93c6546} reuses the Conway transition, so the check applies at protocol major 12.
 * Fixtures 00061-00064.
 */
final class Regression_ndc4_delegatee_drep_registered {

  // ---- (−) admission ------------------------------------------------------------------------

  /** (−) At protocol major 10 and 12, an unregistered DRep, in all three delegation shapes. */
  @Test
  void admissionRefusesADelegationToAnUnregisteredDRep() {
    for (int major : new int[] {10, 11, 12}) {
      for (Cert c : List.of(delegateDRep(drepCred()), delegateBoth(POOL, drepCred()))) {
        Tip tip = new Tip().stake(STAKE).pool(POOL);
        LedgerValidator validator = tip.armed(major, input(1));
        ValidationException refused =
            assertThrows(
                ValidationException.class,
                () -> validator.applyTransaction(tx(1, input(1), List.of(c)), noWits()),
                "major " + major + " " + c);
        ConwayApplyTxErr.DelegateeDRepNotRegistered failure =
            assertInstanceOf(
                ConwayApplyTxErr.DelegateeDRepNotRegistered.class,
                refused.structuredError().orElse(null),
                refused.getMessage());
        assertEquals(0, failure.drep().kind(), "a key-hash credential");
        assertArrayEquals(DREP.hash(), failure.drep().hash());
        assertEquals(
            LedgerValidator.RegistrationRule.DELEGATEE_DREP_NOT_REGISTERED,
            LedgerValidator.RegistrationRule.of(refused).orElseThrow());
        assertTrue(validator.contains(input(1)), "a refused transaction spends nothing");
      }
    }
  }

  /** (−) A DRep an earlier certificate of the same transaction deregistered is gone. */
  @Test
  void aDRepDeregisteredEarlierInTheTransactionIsNotAValidDelegatee() {
    Tip tip = new Tip().stake(STAKE).drep(DREP);
    LedgerValidator validator = tip.armed(10, input(2));
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                validator.applyTransaction(
                    tx(2, input(2), List.of(unregDRep(), delegateDRep(drepCred()))), noWits()));
    assertInstanceOf(
        ConwayApplyTxErr.DelegateeDRepNotRegistered.class, refused.structuredError().get());
  }

  // ---- (+) the valid neighbours -------------------------------------------------------------

  /** (+) The two predefined DReps need no registration, at every protocol major. */
  @Test
  void theAlwaysDRepsAreValidDelegatees() {
    for (int major : new int[] {9, 10, 12}) {
      for (Cert.DRep drep :
          List.of(new Cert.DRep.AlwaysAbstain(), new Cert.DRep.AlwaysNoConfidence())) {
        Tip tip = new Tip().stake(STAKE);
        assertDoesNotThrow(
            () ->
                tip.armed(major, input(3))
                    .applyTransaction(tx(3, input(3), List.of(delegateDRep(drep))), noWits()),
            "major " + major + " " + drep);
      }
    }
  }

  /**
   * (+) A DRep the tip holds, and one an earlier certificate of the same transaction registered.
   */
  @Test
  void aRegisteredDRepIsAValidDelegatee() {
    Tip tip = new Tip().stake(STAKE).drep(DREP);
    assertDoesNotThrow(
        () ->
            tip.armed(10, input(4))
                .applyTransaction(tx(4, input(4), List.of(delegateDRep(drepCred()))), noWits()),
        "registered at the tip");
    assertDoesNotThrow(
        () ->
            new Tip()
                .stake(STAKE)
                .armed(10, input(5))
                .applyTransaction(
                    tx(5, input(5), List.of(regDRep(), delegateDRep(drepCred()))), noWits()),
        "registered earlier in the same transaction");
  }

  /** (+) Bootstrap phase (protocol major 9): an unregistered DRep is accepted. */
  @Test
  void inTheBootstrapPhaseAnUnregisteredDRepIsAccepted() {
    Tip tip = new Tip().stake(STAKE);
    LedgerValidator validator = tip.armed(9, input(6));
    assertDoesNotThrow(
        () ->
            validator.applyTransaction(
                tx(6, input(6), List.of(delegateDRep(drepCred()))), noWits()));
    LedgerValidator followed = tip.bare(9, input(7));
    followed.applyBlockTransaction(
        blockTx(tx(7, input(7), List.of(delegateDRep(drepCred()))), true), Ndc4DelegFixture.SLOT);
    assertEquals(0L, followed.monitoredJudged(MonitoredRule.DELEG_DELEGATEE_DREP));
  }

  // ---- block path ---------------------------------------------------------------------------

  /**
   * Counted under its rule at protocol major 10, applied as the chain says; refused only enforced.
   */
  @Test
  void theBlockPathCountsTheViolationAndRefusesOnlyWhenEnforced() {
    Tip tip = new Tip().stake(STAKE);
    LedgerValidator counting = tip.bare(10, input(8));
    counting.applyBlockTransaction(
        blockTx(tx(8, input(8), List.of(delegateDRep(drepCred()))), true), Ndc4DelegFixture.SLOT);
    assertFalse(counting.contains(input(8)), "applied as the chain says");
    assertEquals(1L, counting.monitoredDivergenceCount(MonitoredRule.DELEG_DELEGATEE_DREP));
    assertEquals(1L, counting.monitoredJudged(MonitoredRule.DELEG_DELEGATEE_DREP));

    LedgerValidator enforcing = tip.bare(10, input(9));
    enforcing.setBlockEnforce(MonitoredRule.DELEG_DELEGATEE_DREP, true);
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                enforcing.applyBlockTransaction(
                    blockTx(tx(9, input(9), List.of(delegateDRep(drepCred()))), true),
                    Ndc4DelegFixture.SLOT));
    assertInstanceOf(
        ConwayApplyTxErr.DelegateeDRepNotRegistered.class, refused.structuredError().get());
  }

  /** A registered DRep, and a same-block registration, are judged and not divergences. */
  @Test
  void aRegisteredDRepIsJudgedWithoutDivergenceOnTheBlockPath() {
    Tip tip = new Tip().stake(STAKE).drep(DREP);
    LedgerValidator validator = tip.bare(10, input(10));
    validator.applyBlockTransaction(
        blockTx(tx(10, input(10), List.of(delegateDRep(drepCred()))), true), Ndc4DelegFixture.SLOT);
    assertEquals(0L, validator.monitoredDivergenceCount(MonitoredRule.DELEG_DELEGATEE_DREP));
    assertEquals(1L, validator.monitoredJudged(MonitoredRule.DELEG_DELEGATEE_DREP));

    LedgerValidator sameTx = new Tip().stake(STAKE).bare(10, input(11));
    sameTx.applyBlockTransaction(
        blockTx(tx(11, input(11), List.of(regDRep(), delegateDRep(drepCred()))), true),
        Ndc4DelegFixture.SLOT);
    assertEquals(0L, sameTx.monitoredDivergenceCount(MonitoredRule.DELEG_DELEGATEE_DREP));
  }

  // ---- the mempool (the wiring the fixtures depend on) --------------------------------------

  /** Through the mempool: the DRep is requested from the source, then judged against it. */
  @Test
  void theMempoolJudgesTheDelegateeDRepAgainstTheTip() {
    Tip tip = new Tip().stake(STAKE);
    Mempool mempool = tip.mempool(10, input(12), input(13));
    assertFalse(mempool.add(held(tx(12, input(12), List.of(delegateDRep(drepCred()))))));
    assertEquals(
        1L,
        mempool
            .registrationRefusals()
            .count(LedgerValidator.RegistrationRule.DELEGATEE_DREP_NOT_REGISTERED));
    tip.drep(DREP);
    assertTrue(mempool.add(held(tx(13, input(13), List.of(delegateDRep(drepCred()))))));
  }
}
