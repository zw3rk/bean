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
package com.zw3rk.bean.index.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.WithdrawalTracker;
import com.zw3rk.bean.index.http.scan.ScanAccountApi;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Transaction.Withdrawal;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression for task #23 (cardanoscan reward-account {@code rewardsWithdrawn}). The withdrawal
 * side of a reward account was null-stubbed: neither {@link LedgerProjection} nor the retained
 * accounting history keeps a per-account running total of the lovelace withdrawn (the accounting
 * {@code LedgerState} only nets withdrawals into the live balance). The {@link WithdrawalTracker}
 * folds the {@code tx_body} withdrawals off the ingest bus, rollback-aware, so {@link
 * ScanAccountApi} serves a real {@code rewardsWithdrawn} instead of {@code null}.
 *
 * <p>This pins the fold + rollback: two withdrawals accumulate, and a rollback of the second must
 * revert the running total (the bug this prevents is an accumulator that double-counts or fails to
 * unwind on a chain reorg).
 */
final class Regression_23_RewardWithdrawals {

  @Test
  void withdrawalFoldAccumulatesAndRollsBack() {
    byte[] account = Fixtures.rewardAccount(0x01);
    Credential cred = Credential.keyHash(Fixtures.hash28(0x01));

    WithdrawalTracker tracker = new WithdrawalTracker();
    tracker.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.txWithdraw(0x10, List.of(new Withdrawal(account, 6_000_000L)))))));
    tracker.apply(
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(
                Fixtures.btx(
                    Fixtures.txWithdraw(0x20, List.of(new Withdrawal(account, 1_500_000L)))))));

    // Both withdrawals counted: 6M + 1.5M.
    assertEquals(7_500_000L, tracker.withdrawnBy(cred));
    ScanAccountApi api = new ScanAccountApi(new LedgerProjection(), null, null, tracker);
    assertTrue(api.account(account).contains("\"rewardsWithdrawn\":7500000"), api.account(account));

    // A reorg drops block 2: the running total must unwind to exactly the first withdrawal.
    tracker.rollbackTo(Fixtures.point(100, 0xA1));
    assertEquals(6_000_000L, tracker.withdrawnBy(cred));
    assertTrue(api.account(account).contains("\"rewardsWithdrawn\":6000000"), api.account(account));
  }
}
