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

import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Finding 2, test 3 — the w36 relaxation is {@code <=}, not {@code <}: draining an account exactly
 * stays valid.
 *
 * <p>{@code withdrawalsThatExceedAccountBalance} accepts {@code withdrawalAmount <= fromCompact
 * (account ^. balanceAccountStateL)} ({@code Account.hs:219-229}), so equality passes. Green today
 * and after; it exists so a fix cannot over-rotate into strict inequality, which would reject every
 * ordinary full withdrawal the network still accepts.
 */
final class Regression_w36_exact_drain_still_valid {

  private static final byte[] INPUT = filled(32, 0xA3);

  @Test
  void drainingTheWholeBalanceStaysValidUnderW36() {
    byte[] tx = withdrawalTx(INPUT, keyRewardAccount(), BALANCE);
    assertDoesNotThrow(
        () ->
            validator(
                    fundedUtxo(INPUT), registeredAccounts(Map.of(keyRewardCredential(), BALANCE)))
                .validate(decode(tx, LeiosPrototype.W36)),
        "declared == balance satisfies declared <= balance");
  }
}
