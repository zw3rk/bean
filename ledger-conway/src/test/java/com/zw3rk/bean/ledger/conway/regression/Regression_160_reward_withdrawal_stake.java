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

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression for #160 — the σ-exactness reward half. {@code applyTransaction} folded
 * inputs/outputs/collateral but <b>ignored reward withdrawals</b>, so a withdrawn reward account
 * kept its stale balance and σ over-counted the delegator (the withdrawn coin is also re-counted
 * via the tx outputs). A Cardano withdrawal must empty the whole reward account.
 *
 * <p>Pins {@code applyTransaction} → withdrawal handling: a withdrawal zeroes exactly the named
 * credential's reward balance and nothing else. Against the pre-fix code the balance stays put and
 * the positive assertion fails.
 */
class Regression_160_reward_withdrawal_stake {

  private static Credential key(int b) {
    byte[] h = new byte[28];
    Arrays.fill(h, (byte) b);
    return Credential.keyHash(h);
  }

  /** The testnet stake-key reward account (CIP-19 type 14) of {@link #key}. */
  private static byte[] rewardAccount(int b) {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0;
    Arrays.fill(a, 1, 29, (byte) b);
    return a;
  }

  private static Transaction withdraw(int txByte, byte[] rewardAccount, long coin) {
    return new Transaction(
        new byte[32],
        List.of(),
        List.of(),
        0L,
        coin,
        0L,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        0L,
        List.of(),
        List.of(new Transaction.Withdrawal(rewardAccount, coin)));
  }

  @Test
  void withdrawalEmptiesExactlyTheNamedRewardAccount() {
    LedgerState ls = new LedgerState();
    ls.seedRewards(Map.of(key(0xAA), 7_000_000L, key(0xBB), 3_000_000L));
    assertEquals(7_000_000L, ls.rewardBalanceOf(key(0xAA)), "seeded");

    // POSITIVE: a tx withdrawing 0xAA's reward empties it (was: stayed 7_000_000 — the σ
    // over-count).
    ls.applyTransaction(withdraw(0x01, rewardAccount(0xAA), 7_000_000L));
    assertEquals(0L, ls.rewardBalanceOf(key(0xAA)), "withdrawn reward account emptied");

    // NEGATIVE: an unrelated account is untouched by another's withdrawal.
    assertEquals(3_000_000L, ls.rewardBalanceOf(key(0xBB)), "other reward accounts unaffected");
  }

  @Test
  void aWithdrawalNamingAnUnknownAccountIsANoOp() {
    LedgerState ls = new LedgerState();
    ls.seedRewards(Map.of(key(0xCC), 5_000_000L));
    // NEGATIVE: withdrawing from a credential with no balance (or an enterprise reward account)
    // does
    // not perturb the tracked balances.
    ls.applyTransaction(withdraw(0x02, rewardAccount(0xDD), 0L));
    assertEquals(5_000_000L, ls.rewardBalanceOf(key(0xCC)), "unrelated balance unchanged");
    assertEquals(0L, ls.rewardBalanceOf(key(0xDD)), "unknown account stays 0");
  }
}
