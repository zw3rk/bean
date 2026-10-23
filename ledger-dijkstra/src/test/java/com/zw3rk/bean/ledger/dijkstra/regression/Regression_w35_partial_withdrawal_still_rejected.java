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
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.fundedUtxo;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.keyRewardAccount;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.keyRewardCredential;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.registeredAccounts;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.validator;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.withdrawalTx;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Finding 2, test 7 — the NO-CHANGE pin for {@code prototype-2026w35}.
 *
 * <p>The partial-withdrawal relaxation arrived with cardano-ledger {@code 99ff8f1b1b} ("Move
 * withdrawals check and application from LEDGER to ENTITIES"), which lands AFTER bean's rule pin
 * {@code 9edd1c664054803348e5f9edfa13529e4e844284}. At that pin Dijkstra's LEDGER rule runs {@code
 * Shelley.testIncompleteAndMissingWithdrawals} unconditionally ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Ledger.hs:408}) and drains with {@code
 * drainAccounts} (:417); there is no mode of any kind ({@code git grep plutusLegacyMode 9edd1c664}
 * returns nothing).
 *
 * <p>So the w35 generation — the one deployed on magic-164 today — must keep rejecting exactly the
 * body test 1 accepts. This is the guard against arming the new rule too widely.
 */
final class Regression_w35_partial_withdrawal_still_rejected {

  private static final byte[] INPUT = filled(32, 0xA1); // the same body test 1 accepts under w36
  private static final long DECLARED = BALANCE - 40_000L;

  @Test
  void theBodyTest1AcceptsUnderW36IsStillRejectedUnderW35() {
    byte[] tx = withdrawalTx(INPUT, keyRewardAccount(), DECLARED);
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () ->
                validator(
                        fundedUtxo(INPUT),
                        registeredAccounts(Map.of(keyRewardCredential(), BALANCE)))
                    .validate(decode(tx, LeiosPrototype.NONE)),
            "w35 has no ENTITIES rule and no legacy mode — exact drain is unconditional");
    assertInstanceOf(
        ConwayApplyTxErr.IncompleteWithdrawals.class,
        rejected.structuredError().orElseThrow(),
        "w35 must be byte-identical to today: IncompleteWithdrawals, not the w36 failure");
  }
}
