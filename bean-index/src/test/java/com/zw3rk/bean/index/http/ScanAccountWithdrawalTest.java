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
package com.zw3rk.bean.index.http;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.AccountingProviderTestFixture;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.LedgerAccountingProjection;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.WithdrawalTracker;
import com.zw3rk.bean.index.http.scan.ScanAccountApi;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.WithdrawalDelta;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Credential;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@link ScanAccountApi} serving a reward account's cumulative {@code rewardsWithdrawn} from the
 * {@link WithdrawalTracker} (synthetic ground truth: the withdrawn coins are fixed by
 * construction), and falling back to the honest null stub when the tracker is absent.
 */
final class ScanAccountWithdrawalTest {

  private final byte[] acctA = Fixtures.rewardAccount(0x01);
  private final byte[] acctB = Fixtures.rewardAccount(0x02);

  /** A tracker with A having withdrawn 5M+2M and B 3M. */
  private WithdrawalTracker tracker() {
    WithdrawalTracker t = new WithdrawalTracker();
    t.apply(
        Fixtures.point(100, 0x11),
        List.of(
            new WithdrawalDelta(credential(0x01), 5_000_000L),
            new WithdrawalDelta(credential(0x02), 3_000_000L)));
    t.apply(Fixtures.point(200, 0x22), List.of(new WithdrawalDelta(credential(0x01), 2_000_000L)));
    return t;
  }

  private static Credential credential(int fill) {
    return new Credential(false, Fixtures.hash28(fill));
  }

  private LedgerAccountingProjection accounting() {
    return AccountingProviderTestFixture.accounting(tracker());
  }

  @Test
  void servesCumulativeWithdrawnPerAccount() {
    ScanAccountApi api = new ScanAccountApi(new LedgerProjection(), accounting(), null);
    // A withdrew 5M + 2M = 7M; B withdrew 3M.
    assertTrue(api.account(acctA).contains("\"rewardsWithdrawn\":7000000"), api.account(acctA));
    assertTrue(api.account(acctB).contains("\"rewardsWithdrawn\":3000000"), api.account(acctB));
    // The reward-history route serves the same figure.
    assertTrue(api.rewardHistory(acctA).contains("\"rewardsWithdrawn\":7000000"));
  }

  @Test
  void accountThatNeverWithdrewIsZero() {
    ScanAccountApi api = new ScanAccountApi(new LedgerProjection(), accounting(), null);
    byte[] neverWithdrew = Fixtures.rewardAccount(0x09);
    assertTrue(
        api.account(neverWithdrew).contains("\"rewardsWithdrawn\":0"), api.account(neverWithdrew));
  }

  @Test
  void withoutTheTrackerRewardsWithdrawnStaysStubbed() {
    // No provider-backed accounting → honest null stub.
    ScanAccountApi stubbed =
        new ScanAccountApi(new LedgerProjection(), LedgerAccountingProjection.unavailable(), null);
    assertTrue(
        stubbed.account(acctA).contains("\"rewardsWithdrawn\":null"), stubbed.account(acctA));
    assertTrue(stubbed.rewardHistory(acctA).contains("\"rewardsWithdrawn\":null"));
  }
}
