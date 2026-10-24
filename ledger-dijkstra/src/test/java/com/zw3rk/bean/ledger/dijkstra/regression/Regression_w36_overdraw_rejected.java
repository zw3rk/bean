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
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Finding 2, test 2 — permitting PARTIAL withdrawals must not permit OVERDRAWING one.
 *
 * <p>The w36 non-legacy predicate is {@code withdrawalsThatExceedAccountBalance} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/State/Account.hs:219-229} at cardano-ledger {@code
 * 1587f21a7d1306dc590c2749a5c66232ef66aad0}): acceptable iff {@code declared <= balance}. A
 * transaction declaring more fails {@code ExceededBalancesInWithdrawals} ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Entities.hs:114}, sum tag 3) carrying a
 * {@code Mismatch RelLTEQ Coin} whose {@code supplied} is the declared amount and whose {@code
 * expected} is the balance ({@code Account.hs:255-259}).
 *
 * <p>This matters more than the accept case: {@code applyWithdrawals} subtracts with upstream's
 * unguarded Word64 {@code subtractCompactCoin} ({@code Coin.hs:211-218}), which is safe only
 * because this rule ran first.
 *
 * <p><b>Teeth:</b> weaken the rule to accept any amount and this fails; report the overdraw as
 * {@code IncompleteWithdrawals} and the type assertion fails.
 */
final class Regression_w36_overdraw_rejected {

  private static final byte[] INPUT = filled(32, 0xA2);
  private static final long DECLARED = BALANCE + 1L;

  @Test
  void withdrawingMoreThanTheAccountHoldsIsRejectedAsExceededBalances() {
    byte[] tx = withdrawalTx(INPUT, keyRewardAccount(), DECLARED);
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () ->
                validator(
                        fundedUtxo(INPUT),
                        registeredAccounts(Map.of(keyRewardCredential(), BALANCE)))
                    .validate(decode(tx, LeiosPrototype.W42)),
            "declared > balance violates withdrawalsThatExceedAccountBalance");

    ConwayApplyTxErr.ExceededBalancesInWithdrawals err =
        assertInstanceOf(
            ConwayApplyTxErr.ExceededBalancesInWithdrawals.class,
            rejected.structuredError().orElseThrow(),
            "an overdraw is ExceededBalancesInWithdrawals, NOT IncompleteWithdrawals — the two"
                + " tell a client opposite things about what the network requires");
    assertEquals(1, err.withdrawals().size());
    ConwayApplyTxErr.IncompleteWithdrawals.Mismatch mismatch = err.withdrawals().get(0);
    assertArrayEquals(keyRewardAccount(), mismatch.rewardAccount());
    assertEquals(DECLARED, mismatch.supplied(), "Mismatch.supplied is the DECLARED withdrawal");
    assertEquals(BALANCE, mismatch.expected(), "Mismatch.expected is the account BALANCE");
  }
}
