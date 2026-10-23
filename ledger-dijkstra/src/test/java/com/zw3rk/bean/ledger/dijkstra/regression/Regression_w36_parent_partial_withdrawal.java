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
package com.zw3rk.bean.ledger.dijkstra.regression;

import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.BALANCE;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.decode;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.filled;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.hierarchyUtxo;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.hierarchyWithParentWithdrawal;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.keyRewardAccount;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.keyRewardCredential;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.registeredAccounts;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.validator;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Finding 2, test 8 — the HIERARCHICAL path gets the same w36 rule as the single-level one.
 *
 * <p>{@code DijkstraLedgerValidator.validateWithSubTransactions} never enters Conway's {@code
 * applyTransaction}; it invokes the withdrawal rule itself against a parent-level validator
 * (BEAN-AR-20260818-28). Upstream's {@code scriptsNeeded} is computed per body ({@code
 * getDijkstraScriptsNeeded} does not recurse into sub-transactions, {@code Dijkstra/UTxO.hs:187-197}
 * at {@code 1587f21a7d1306dc590c2749a5c66232ef66aad0}), so the parent's mode is a function of the
 * PARENT body's needs and the parent witness set alone.
 *
 * <p>Forgetting this call site is one of the two "too strict" failure modes: a partial withdrawal
 * the network accepts would keep failing whenever the transaction happens to carry a
 * sub-transaction.
 *
 * <p>Sub-level withdrawals stay refused outright ({@code requireNoUncheckedWithdrawals}) — that is
 * SUBENTITIES scope and is pinned by {@code Regression_204_subtx_withdrawal_fails_closed}.
 */
final class Regression_w36_parent_partial_withdrawal {

  private static final byte[] PARENT_IN = filled(32, 0xC1);
  private static final byte[] SUB_IN = filled(32, 0xC2);
  private static final long DECLARED = BALANCE - 40_000L;

  @Test
  void aParentPartialWithdrawalIsValidUnderW36() {
    byte[] tx =
        hierarchyWithParentWithdrawal(PARENT_IN, SUB_IN, keyRewardAccount(), DECLARED);
    assertDoesNotThrow(
        () ->
            validator(
                    hierarchyUtxo(PARENT_IN, SUB_IN),
                    registeredAccounts(Map.of(keyRewardCredential(), BALANCE)))
                .validate(decode(tx, LeiosPrototype.W36)),
        "the hierarchical path must run the same w36 rule the single-level path runs");
  }

  @Test
  void theSameHierarchyIsStillRejectedUnderW35() {
    byte[] tx =
        hierarchyWithParentWithdrawal(PARENT_IN, SUB_IN, keyRewardAccount(), DECLARED);
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () ->
                validator(
                        hierarchyUtxo(PARENT_IN, SUB_IN),
                        registeredAccounts(Map.of(keyRewardCredential(), BALANCE)))
                    .validate(decode(tx, LeiosPrototype.NONE)),
            "w35 keeps exact drain on the hierarchical path too");
    assertInstanceOf(
        ConwayApplyTxErr.IncompleteWithdrawals.class, rejected.structuredError().orElseThrow());
  }

  @Test
  void aParentOverdrawIsStillRejectedUnderW36() {
    byte[] tx =
        hierarchyWithParentWithdrawal(PARENT_IN, SUB_IN, keyRewardAccount(), BALANCE + 1);
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () ->
                validator(
                        hierarchyUtxo(PARENT_IN, SUB_IN),
                        registeredAccounts(Map.of(keyRewardCredential(), BALANCE)))
                    .validate(decode(tx, LeiosPrototype.W36)),
            "declared > balance is rejected on the hierarchical path too");
    assertInstanceOf(
        ConwayApplyTxErr.ExceededBalancesInWithdrawals.class,
        rejected.structuredError().orElseThrow());
  }
}
