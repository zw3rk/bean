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
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.blockTx;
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

import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.Tip;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * NDC-4 POOL: retiring a pool that is not registered is refused with {@code
 * StakePoolNotRegisteredOnKeyPOOL} (POOL Sum 0, wire {@code [0, KeyHash]}), before the retirement
 * epoch bound is considered.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, {@code Shelley/Rules/Pool.hs:308} ({@code
 * Map.member sppId psStakePools ?! StakePoolNotRegisteredOnKeyPOOL}), ahead of {@code :309-321};
 * the relays' {@code cardano-ledger-conway-1.22.1.0}: {@code :312}; Dijkstra pin {@code d93c6546}:
 * {@code Dijkstra/Rules/Pool.hs:191}. Fixtures 00112 and 00113.
 */
final class Regression_ndc4_pool_retire_registered {

  private static final int MAJOR = 10;

  // ---- (−) admission ------------------------------------------------------------------------

  /** (−) Retire a pool nobody registered, counted under its registration rule. */
  @Test
  void admissionRefusesTheRetirementOfAnUnregisteredPool() {
    Tip tip = new Tip().pool(OTHER_POOL);
    LedgerValidator validator = tip.armed(MAJOR, input(1));
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validator.applyTransaction(tx(1, input(1), List.of(retire(POOL))), noWits()));
    ConwayApplyTxErr.PoolNotRegistered failure =
        assertInstanceOf(
            ConwayApplyTxErr.PoolNotRegistered.class,
            refused.structuredError().orElse(null),
            refused.getMessage());
    assertArrayEquals(POOL, failure.poolKeyHash());
    assertEquals(
        LedgerValidator.RegistrationRule.POOL_NOT_REGISTERED,
        LedgerValidator.RegistrationRule.of(refused).orElseThrow());
    assertTrue(validator.contains(input(1)), "a refused transaction spends nothing");
  }

  /** (−) With a required cert state absent, the rule fails closed with no structured error. */
  @Test
  void admissionFailsClosedWithoutACertState() {
    LedgerValidator validator = new Tip().pool(POOL).armed(MAJOR, input(2));
    validator.setCertState(null);
    validator.requireCertState();
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validator.applyTransaction(tx(2, input(2), List.of(retire(POOL))), noWits()));
    assertTrue(
        refused.getMessage().contains("certificate state unavailable"), refused.getMessage());
    assertTrue(refused.structuredError().isEmpty());
  }

  // ---- (+) the valid neighbours -------------------------------------------------------------

  /**
   * (+) A pool the tip holds, one registered earlier in the same transaction, and a retiring one.
   */
  @Test
  void aRegisteredPoolMayBeRetired() {
    Tip tip = new Tip().pool(POOL);
    assertDoesNotThrow(
        () ->
            tip.armed(MAJOR, input(3))
                .applyTransaction(tx(3, input(3), List.of(retire(POOL))), noWits()),
        "registered at the tip");
    assertDoesNotThrow(
        () ->
            new Tip()
                .armed(MAJOR, input(4))
                .applyTransaction(tx(4, input(4), List.of(regPool(POOL), retire(POOL))), noWits()),
        "registered earlier in the same transaction");
    assertDoesNotThrow(
        () ->
            tip.armed(MAJOR, input(5))
                .applyTransaction(tx(5, input(5), List.of(retire(POOL), retire(POOL))), noWits()),
        "a retiring pool stays registered until POOLREAP");
  }

  /** (+) A validator that is not armed is the chain-data posture and does not judge. */
  @Test
  void anUnarmedValidatorDoesNotJudgeAtTheAdmissionEntry() {
    LedgerValidator validator = new Tip().bare(MAJOR, input(6));
    assertDoesNotThrow(
        () -> validator.applyTransaction(tx(6, input(6), List.of(retire(POOL))), noWits()));
  }

  // ---- block path ---------------------------------------------------------------------------

  /** Counted under its rule, applied as the chain says, refused only when enforced. */
  @Test
  void theBlockPathCountsTheViolationAndRefusesOnlyWhenEnforced() {
    Tip tip = new Tip();
    LedgerValidator counting = tip.bare(MAJOR, input(7));
    counting.applyBlockTransaction(
        blockTx(tx(7, input(7), List.of(retire(POOL))), true), Ndc4DelegFixture.SLOT);
    assertFalse(counting.contains(input(7)), "applied as the chain says");
    assertEquals(1L, counting.monitoredDivergenceCount(MonitoredRule.POOL_RETIRE_REGISTERED));
    assertEquals(1L, counting.monitoredJudged(MonitoredRule.POOL_RETIRE_REGISTERED));

    LedgerValidator enforcing = tip.bare(MAJOR, input(8));
    enforcing.setBlockEnforce(MonitoredRule.POOL_RETIRE_REGISTERED, true);
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                enforcing.applyBlockTransaction(
                    blockTx(tx(8, input(8), List.of(retire(POOL))), true), Ndc4DelegFixture.SLOT));
    assertInstanceOf(ConwayApplyTxErr.PoolNotRegistered.class, refused.structuredError().get());
  }

  /** A registered pool is judged without divergence; without a cert state nothing is judged. */
  @Test
  void aRegisteredPoolIsJudgedAndAMissingStateIsUnjudged() {
    LedgerValidator registered = new Tip().pool(POOL).bare(MAJOR, input(9));
    registered.applyBlockTransaction(
        blockTx(tx(9, input(9), List.of(retire(POOL))), true), Ndc4DelegFixture.SLOT);
    assertEquals(0L, registered.monitoredDivergenceCount(MonitoredRule.POOL_RETIRE_REGISTERED));
    assertEquals(1L, registered.monitoredJudged(MonitoredRule.POOL_RETIRE_REGISTERED));

    LedgerValidator unjudged = new Tip().bare(MAJOR, input(10));
    unjudged.setCertState(null);
    unjudged.requireCertState();
    assertDoesNotThrow(
        () ->
            unjudged.applyBlockTransaction(
                blockTx(tx(10, input(10), List.of(retire(POOL))), true), Ndc4DelegFixture.SLOT));
    assertEquals(0L, unjudged.monitoredJudged(MonitoredRule.POOL_RETIRE_REGISTERED));
    assertEquals(0L, unjudged.monitoredDivergenceCount(MonitoredRule.POOL_RETIRE_REGISTERED));
  }

  // ---- the mempool (the wiring the fixtures depend on) --------------------------------------

  /** Through the mempool: the pool is requested from the source, then judged against it. */
  @Test
  void theMempoolJudgesTheRetirementAgainstTheTip() {
    Tip tip = new Tip();
    Mempool mempool = tip.mempool(MAJOR, input(11), input(12));
    assertFalse(mempool.add(held(tx(11, input(11), List.of(retire(POOL))))));
    assertEquals(
        1L,
        mempool.registrationRefusals().count(LedgerValidator.RegistrationRule.POOL_NOT_REGISTERED));
    tip.pool(POOL);
    assertTrue(mempool.add(held(tx(12, input(12), List.of(retire(POOL))))));
  }
}
