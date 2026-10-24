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

import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.OTHER_POOL;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.POOL;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.STAKE;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.blockTx;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.delegateBoth;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.delegatePool;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.drepCred;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.held;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.input;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.noWits;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.regPool;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.retire;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.tx;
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
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.Tip;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * NDC-4 DELEG: a stake delegation to a pool that is not registered is refused with {@code
 * DelegateeStakePoolNotRegisteredDELEG} (DELEG Sum 6, wire {@code [6, KeyHash]}).
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, {@code Conway/Rules/Deleg.hs:218-222} ({@code
 * targetPool `Map.member` pools}), applied at {@code :231-233} for {@code DelegStake} and {@code
 * DelegStakeVote}, called at {@code :283} ({@code ConwayDelegCert}) and {@code :299} ({@code
 * ConwayRegDelegCert}); the relays' {@code cardano-ledger-conway-1.22.1.0}: the same lines;
 * Dijkstra pin {@code d93c6546}: {@code Dijkstra/Rules/Deleg.hs:8-17} reuses the Conway transition.
 * Fixtures 00065-00068. Certificates apply in order, and a pool scheduled for retirement stays in
 * {@code psStakePools} until POOLREAP.
 */
final class Regression_ndc4_delegatee_pool_registered {

  private static final int MAJOR = 10;

  // ---- (−) admission ------------------------------------------------------------------------

  /** (−) A delegation to a pool the tip does not hold, counted under its registration rule. */
  @Test
  void admissionRefusesADelegationToAnUnregisteredPool() {
    Tip tip = new Tip().stake(STAKE);
    for (Cert c : List.of(delegatePool(POOL), delegateBoth(POOL, drepCred()))) {
      LedgerValidator validator = tip.armed(MAJOR, input(1));
      ValidationException refused =
          assertThrows(
              ValidationException.class,
              () -> validator.applyTransaction(tx(1, input(1), List.of(c)), noWits()),
              c.toString());
      ConwayApplyTxErr.DelegateeStakePoolNotRegistered failure =
          assertInstanceOf(
              ConwayApplyTxErr.DelegateeStakePoolNotRegistered.class,
              refused.structuredError().orElse(null),
              refused.getMessage());
      assertArrayEquals(POOL, failure.poolKeyHash());
      assertEquals(
          LedgerValidator.RegistrationRule.DELEGATEE_POOL_NOT_REGISTERED,
          LedgerValidator.RegistrationRule.of(refused).orElseThrow());
      assertTrue(validator.contains(input(1)), "a refused transaction spends nothing");
    }
  }

  /** (−) The register-and-delegate form (tag 11) is the same rule. */
  @Test
  void admissionRefusesARegisterAndDelegateToAnUnregisteredPool() {
    Tip tip = new Tip();
    LedgerValidator validator = tip.armed(MAJOR, input(2));
    Cert regDeleg =
        new Cert.RegDeleg(STAKE, new Cert.Delegatee.Stake(POOL), Ndc4DelegFixture.KEY_DEPOSIT);
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validator.applyTransaction(tx(2, input(2), List.of(regDeleg)), noWits()));
    assertInstanceOf(
        ConwayApplyTxErr.DelegateeStakePoolNotRegistered.class, refused.structuredError().get());
  }

  /** (−) With a required cert state absent, the rule fails closed with no structured error. */
  @Test
  void admissionFailsClosedWithoutACertState() {
    Tip tip = new Tip().stake(STAKE).pool(POOL);
    LedgerValidator validator = tip.armed(MAJOR, input(3));
    validator.setCertState(null);
    validator.requireCertState();
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                validator.applyTransaction(tx(3, input(3), List.of(delegatePool(POOL))), noWits()));
    assertTrue(
        refused.getMessage().contains("certificate state unavailable"), refused.getMessage());
    assertTrue(refused.structuredError().isEmpty());
  }

  // ---- (+) the valid neighbours -------------------------------------------------------------

  /** (+) A pool the tip holds, one registered earlier in the same transaction, one retiring. */
  @Test
  void aRegisteredPoolIsAValidDelegatee() {
    Tip tip = new Tip().stake(STAKE).pool(POOL);
    assertDoesNotThrow(
        () ->
            tip.armed(MAJOR, input(4))
                .applyTransaction(tx(4, input(4), List.of(delegatePool(POOL))), noWits()),
        "registered at the tip");
    assertDoesNotThrow(
        () ->
            new Tip()
                .stake(STAKE)
                .armed(MAJOR, input(5))
                .applyTransaction(
                    tx(5, input(5), List.of(regPool(OTHER_POOL), delegatePool(OTHER_POOL))),
                    noWits()),
        "registered by an earlier certificate of the same transaction");
    assertDoesNotThrow(
        () ->
            tip.armed(MAJOR, input(6))
                .applyTransaction(
                    tx(6, input(6), List.of(retire(POOL), delegatePool(POOL))), noWits()),
        "a retiring pool is still registered until POOLREAP");
  }

  /** (+) A vote-only delegation names no pool and needs no pool state. */
  @Test
  void aVoteOnlyDelegationNamesNoPool() {
    Tip tip = new Tip().stake(STAKE);
    LedgerValidator validator = tip.armed(MAJOR, input(7));
    assertDoesNotThrow(
        () ->
            validator.applyTransaction(
                tx(
                    7,
                    input(7),
                    List.of(Ndc4DelegFixture.delegateDRep(new Cert.DRep.AlwaysAbstain()))),
                noWits()));
  }

  /** (+) A validator that is not armed is the chain-data posture and does not judge. */
  @Test
  void anUnarmedValidatorDoesNotJudgeAtTheAdmissionEntry() {
    Tip tip = new Tip().stake(STAKE);
    LedgerValidator validator = tip.bare(MAJOR, input(8));
    assertDoesNotThrow(
        () -> validator.applyTransaction(tx(8, input(8), List.of(delegatePool(POOL))), noWits()));
  }

  // ---- block path ---------------------------------------------------------------------------

  /**
   * The block path counts the violation, judges it, and applies the transaction as the chain says.
   */
  @Test
  void aFollowedBlockCountsTheViolationAndAppliesTheTransaction() {
    Tip tip = new Tip().stake(STAKE);
    LedgerValidator validator = tip.bare(MAJOR, input(9));
    Transaction tx = tx(9, input(9), List.of(delegatePool(POOL)));
    assertDoesNotThrow(
        () -> validator.applyBlockTransaction(blockTx(tx, true), Ndc4DelegFixture.SLOT));
    assertFalse(validator.contains(input(9)), "applied as the chain says");
    assertEquals(1L, validator.monitoredDivergenceCount(MonitoredRule.DELEG_DELEGATEE_POOL));
    assertEquals(1L, validator.monitoredJudged(MonitoredRule.DELEG_DELEGATEE_POOL));
  }

  /** A registered pool is judged, and is not a divergence. */
  @Test
  void aRegisteredPoolIsJudgedWithoutDivergenceOnTheBlockPath() {
    Tip tip = new Tip().stake(STAKE).pool(POOL);
    LedgerValidator validator = tip.bare(MAJOR, input(10));
    validator.applyBlockTransaction(
        blockTx(tx(10, input(10), List.of(delegatePool(POOL))), true), Ndc4DelegFixture.SLOT);
    assertEquals(0L, validator.monitoredDivergenceCount(MonitoredRule.DELEG_DELEGATEE_POOL));
    assertEquals(1L, validator.monitoredJudged(MonitoredRule.DELEG_DELEGATEE_POOL));
  }

  /** Enforced (the switch on), the same block is refused with the structured error. */
  @Test
  void enforcedTheBlockPathRefusesTheTransaction() {
    Tip tip = new Tip().stake(STAKE);
    LedgerValidator validator = tip.bare(MAJOR, input(11));
    validator.setBlockEnforce(MonitoredRule.DELEG_DELEGATEE_POOL, true);
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                validator.applyBlockTransaction(
                    blockTx(tx(11, input(11), List.of(delegatePool(POOL))), true),
                    Ndc4DelegFixture.SLOT));
    assertInstanceOf(
        ConwayApplyTxErr.DelegateeStakePoolNotRegistered.class, refused.structuredError().get());
    assertTrue(validator.contains(input(11)));
  }

  /** Without a cert state nothing is judged: no throw, no count, no judged tick. */
  @Test
  void withoutACertStateTheBlockPathIsUnjudged() {
    Tip tip = new Tip();
    LedgerValidator validator = tip.bare(MAJOR, input(12));
    validator.setCertState(null);
    validator.requireCertState();
    assertDoesNotThrow(
        () ->
            validator.applyBlockTransaction(
                blockTx(tx(12, input(12), List.of(delegatePool(POOL))), true),
                Ndc4DelegFixture.SLOT));
    assertEquals(0L, validator.monitoredJudged(MonitoredRule.DELEG_DELEGATEE_POOL));
    assertEquals(0L, validator.monitoredDivergenceCount(MonitoredRule.DELEG_DELEGATEE_POOL));
  }

  /** A chain-invalid transaction runs no CERTS rule. */
  @Test
  void aChainInvalidTransactionIsNotJudged() {
    Tip tip = new Tip().stake(STAKE);
    LedgerValidator validator = tip.bare(MAJOR, input(13), input(16));
    assertDoesNotThrow(
        () ->
            validator.applyBlockTransaction(
                blockTx(
                    Ndc4DelegFixture.txWithCollateral(
                        13, input(13), input(16), List.of(delegatePool(POOL))),
                    false),
                Ndc4DelegFixture.SLOT));
    assertEquals(0L, validator.monitoredJudged(MonitoredRule.DELEG_DELEGATEE_POOL));
  }

  // ---- the mempool (the wiring the fixtures depend on) --------------------------------------

  /** Through the mempool: refused when the pool is unregistered, admitted when the tip holds it. */
  @Test
  void theMempoolJudgesTheDelegateePoolAgainstTheTip() {
    Tip tip = new Tip().stake(STAKE);
    Mempool mempool = tip.mempool(MAJOR, input(14), input(15));
    assertFalse(mempool.add(held(tx(14, input(14), List.of(delegatePool(POOL))))));
    assertEquals(
        1L,
        mempool
            .registrationRefusals()
            .count(LedgerValidator.RegistrationRule.DELEGATEE_POOL_NOT_REGISTERED));
    tip.pool(POOL);
    assertTrue(mempool.add(held(tx(15, input(15), List.of(delegatePool(POOL))))));
  }
}
