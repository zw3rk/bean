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

import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.POOL;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.STAKE;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.blockTx;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.delegatePool;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.held;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.input;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.noWits;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.regStake;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.tx;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.unregStake;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.Tip;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * NDC-4 DELEG: a delegation certificate from a stake credential that has no account is refused with
 * {@code StakeKeyNotRegisteredDELEG} (DELEG Sum 3, wire {@code [3, Credential]}) — the same
 * constructor and tag as the deregistration case.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, {@code Conway/Rules/Deleg.hs:284-287} ({@code
 * ConwayDelegCert}: {@code lookupAccountStateIntern stakeCred accounts}, {@code Nothing ->
 * failBecause StakeKeyNotRegisteredDELEG}; the fixtures' filing cites {@code :274}, which is the
 * deregistration arm); the relays' {@code cardano-ledger-conway-1.22.1.0}: {@code :284-287};
 * Dijkstra pin {@code d93c6546} reuses the Conway transition. Fixtures 00100 and 00101 (00102 and
 * 00103 also need the NDC-5 group order). Certificates apply in order, so a registration earlier in
 * the same transaction counts and a deregistration removes the account.
 */
final class Regression_ndc4_delegator_registered {

  // ---- (−) admission ------------------------------------------------------------------------

  /** (−) A delegation from a credential that was never registered. */
  @Test
  void admissionRefusesADelegationFromAnUnregisteredCredential() {
    Tip tip = new Tip().pool(POOL);
    LedgerValidator validator = tip.armed(10, input(1));
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                validator.applyTransaction(tx(1, input(1), List.of(delegatePool(POOL))), noWits()));
    assertInstanceOf(ConwayApplyTxErr.StakeKeyNotRegistered.class, refused.structuredError().get());
    assertEquals(
        LedgerValidator.RegistrationRule.STAKE_NOT_REGISTERED,
        LedgerValidator.RegistrationRule.of(refused).orElseThrow());
    assertTrue(validator.contains(input(1)), "a refused transaction spends nothing");
  }

  /** (−) Deregister then delegate in one transaction (the 00100 shape): the account is gone. */
  @Test
  void aDelegationAfterTheSameTransactionDeregisteredTheCredentialIsRefused() {
    Tip tip = new Tip().stake(STAKE).pool(POOL);
    LedgerValidator validator = tip.armed(10, input(2));
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                validator.applyTransaction(
                    tx(2, input(2), List.of(unregStake(), delegatePool(POOL))), noWits()));
    assertInstanceOf(ConwayApplyTxErr.StakeKeyNotRegistered.class, refused.structuredError().get());
  }

  /** (−) A pass whose account union omits the delegator fails closed, not "unregistered". */
  @Test
  void aSnapshotThatNeverResolvedTheDelegatorRefusesInsteadOfJudging() {
    Tip tip = new Tip().stake(STAKE).pool(POOL);
    LedgerValidator validator = tip.armed(10, input(3));
    validator.pinAccounts(
        new RewardAccountView.Overlay(
            new RewardAccountView.Accounts(java.util.Set.of(), java.util.Map.of(), 0)));
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                validator.applyTransaction(tx(3, input(3), List.of(delegatePool(POOL))), noWits()));
    assertTrue(refused.getMessage().contains("does not cover"), refused.getMessage());
  }

  // ---- (+) the valid neighbours -------------------------------------------------------------

  /** (+) Registered at the tip, and registered earlier in the same transaction. */
  @Test
  void aRegisteredDelegatorMayDelegate() {
    Tip tip = new Tip().stake(STAKE).pool(POOL);
    assertDoesNotThrow(
        () ->
            tip.armed(10, input(4))
                .applyTransaction(tx(4, input(4), List.of(delegatePool(POOL))), noWits()),
        "registered at the tip");
    assertDoesNotThrow(
        () ->
            new Tip()
                .pool(POOL)
                .armed(10, input(5))
                .applyTransaction(
                    tx(5, input(5), List.of(regStake(), delegatePool(POOL))), noWits()),
        "registered earlier in the same transaction");
  }

  // ---- block path ---------------------------------------------------------------------------

  /** Counted under its rule, applied as the chain says, refused only when enforced. */
  @Test
  void theBlockPathCountsTheViolationAndRefusesOnlyWhenEnforced() {
    Tip tip = new Tip().pool(POOL);
    LedgerValidator counting = tip.bare(10, input(6));
    counting.applyBlockTransaction(
        blockTx(tx(6, input(6), List.of(delegatePool(POOL))), true), Ndc4DelegFixture.SLOT);
    assertFalse(counting.contains(input(6)), "applied as the chain says");
    assertEquals(1L, counting.monitoredDivergenceCount(MonitoredRule.DELEG_DELEGATOR_REGISTERED));
    assertEquals(1L, counting.monitoredJudged(MonitoredRule.DELEG_DELEGATOR_REGISTERED));

    LedgerValidator enforcing = tip.bare(10, input(7));
    enforcing.setBlockEnforce(MonitoredRule.DELEG_DELEGATOR_REGISTERED, true);
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                enforcing.applyBlockTransaction(
                    blockTx(tx(7, input(7), List.of(delegatePool(POOL))), true),
                    Ndc4DelegFixture.SLOT));
    assertInstanceOf(ConwayApplyTxErr.StakeKeyNotRegistered.class, refused.structuredError().get());
  }

  /** A registered delegator is judged and is not a divergence; so is a same-transaction one. */
  @Test
  void aRegisteredDelegatorIsJudgedWithoutDivergenceOnTheBlockPath() {
    Tip tip = new Tip().stake(STAKE).pool(POOL);
    LedgerValidator validator = tip.bare(10, input(8));
    validator.applyBlockTransaction(
        blockTx(tx(8, input(8), List.of(delegatePool(POOL))), true), Ndc4DelegFixture.SLOT);
    assertEquals(0L, validator.monitoredDivergenceCount(MonitoredRule.DELEG_DELEGATOR_REGISTERED));
    assertEquals(1L, validator.monitoredJudged(MonitoredRule.DELEG_DELEGATOR_REGISTERED));

    LedgerValidator sameTx = new Tip().pool(POOL).bare(10, input(9));
    sameTx.applyBlockTransaction(
        blockTx(tx(9, input(9), List.of(regStake(), delegatePool(POOL))), true),
        Ndc4DelegFixture.SLOT);
    assertEquals(0L, sameTx.monitoredDivergenceCount(MonitoredRule.DELEG_DELEGATOR_REGISTERED));
  }

  // ---- the mempool (the wiring the fixtures depend on) --------------------------------------

  /** Through the mempool: the delegator's account is resolved, then judged. */
  @Test
  void theMempoolJudgesTheDelegatorAgainstTheTip() {
    Tip tip = new Tip().pool(POOL);
    Mempool mempool = tip.mempool(10, input(10), input(11));
    assertFalse(mempool.add(held(tx(10, input(10), List.of(delegatePool(POOL))))));
    assertEquals(
        1L,
        mempool
            .registrationRefusals()
            .count(LedgerValidator.RegistrationRule.STAKE_NOT_REGISTERED));
    tip.stake(STAKE);
    assertTrue(mempool.add(held(tx(11, input(11), List.of(delegatePool(POOL))))));
  }
}
