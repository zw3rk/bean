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
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Finding 2, test 4 — a ZERO withdrawal from a FUNDED registered account is valid under w36.
 *
 * <p>{@code 0 <= balance} for every balance, so the non-legacy predicate admits it ({@code
 * Account.hs:219-229}) and {@code applyWithdrawals} subtracts nothing ({@code Account.hs:284-292}).
 * Under the old exact-drain rule the same transaction was {@code IncompleteWithdrawals} whenever the
 * account held anything, which is the shape a wallet produces when it names an account it does not
 * actually want to empty.
 *
 * <p>Distinct from the case bean already accepted: a zero withdrawal from a registered account whose
 * balance is <em>also</em> zero (documented at {@code LedgerValidator}'s drain-rule javadoc), which
 * is valid in both modes because {@code 0 == 0}.
 */
final class Regression_w36_zero_withdrawal_valid {

  private static final byte[] INPUT = filled(32, 0xA4);

  @Test
  void aZeroWithdrawalFromAFundedAccountIsValidUnderW36() {
    byte[] tx = withdrawalTx(INPUT, keyRewardAccount(), 0L);
    assertDoesNotThrow(
        () ->
            validator(
                    fundedUtxo(INPUT), registeredAccounts(Map.of(keyRewardCredential(), BALANCE)))
                .validate(decode(tx, LeiosPrototype.W36)),
        "0 <= balance, so the non-legacy branch admits a zero withdrawal from a funded account");
  }

  @Test
  void aZeroWithdrawalLeavesTheBalanceUntouched() {
    byte[] tx = withdrawalTx(INPUT, keyRewardAccount(), 0L);
    DijkstraLedgerValidator validator =
        validator(fundedUtxo(INPUT), registeredAccounts(Map.of(keyRewardCredential(), BALANCE)));
    RewardAccountView.Overlay pass =
        LedgerValidator.openAccountsPass(
            registeredAccounts(Map.of(keyRewardCredential(), BALANCE)),
            List.of(DijkstraLedgerValidator.conwayProjection(decode(tx, LeiosPrototype.W36))));
    pass.setWithdrawalPrototype(LeiosPrototype.W36);
    validator.pinAccounts(pass);

    assertDoesNotThrow(() -> validator.validate(decode(tx, LeiosPrototype.W36)));

    assertEquals(
        BALANCE,
        pass.balanceOf(keyRewardCredential()),
        "subtracting the declared 0 must leave the balance alone — zeroing it here would make the"
            + " next transaction in the pass see an empty account that the chain still funds");
  }
}
