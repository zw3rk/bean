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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance.GovAction.TreasuryWithdrawals;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * HC43 — an enacted {@code TreasuryWithdrawals} whose reward account names no credential (a 29-byte
 * value whose header is not an account header) was merged under a {@code null} key and then skipped
 * as unclaimed: the coin stayed in the treasury with no signal. Upstream keys {@code
 * ensWithdrawals} by decoded RewardAccounts (cardano-ledger {@code a8202cd7f3}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Enact.hs:97-103}), which cannot be malformed, so
 * such a state is not the chain's; the strict accounting projection now fails closed on it.
 */
final class Regression_hc43_malformed_enacted_withdrawal_account_fails_closed {

  private static byte[] account(int header, int fill) {
    byte[] a = new byte[29];
    a[0] = (byte) header;
    Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  private static Credential cred(int fill) {
    byte[] h = new byte[28];
    Arrays.fill(h, (byte) fill);
    return Credential.keyHash(h);
  }

  private static LedgerAccountingGovernanceState.BoundaryPlan plan(TreasuryWithdrawals w) {
    return new LedgerAccountingGovernanceState.BoundaryPlan(
        false, new byte[0], 1L, null, new LinkedHashSet<>(), List.of(w));
  }

  private static TreasuryWithdrawals withdrawals(List<byte[]> accounts, List<Long> coins) {
    return new TreasuryWithdrawals(accounts, coins, BigInteger.ZERO, Optional.empty());
  }

  @Test
  void aMalformedAccountFailsTheBoundaryPlanInsteadOfMergingNull() {
    // (−) before: the plan's map held a null key and nothing signalled it.
    TreasuryWithdrawals w =
        withdrawals(List.of(account(0xE0, 0x51), account(0x01, 0x52)), List.of(10L, 20L));
    assertThrows(IllegalStateException.class, plan(w)::withdrawalsByCredential);
  }

  @Test
  void aMalformedAccountFailsTheConwayPayoutBeforeAnythingMoves() {
    // (−) before: the coin silently stayed in the treasury.
    LedgerState ls = new LedgerState();
    ls.seedPots(new Pots(1_000L, 0L, 0L));
    ls.seedRegisteredStake(Set.of(cred(0x53)));
    assertThrows(
        IllegalStateException.class,
        () ->
            ls.applyEnactedTreasuryWithdrawals(
                List.of(account(0xE0, 0x53), account(0x01, 0x54)), List.of(100L, 200L)));
    assertEquals(1_000L, ls.pots().orElseThrow().treasury(), "nothing moved");
    assertEquals(0L, ls.rewardBalanceOf(cred(0x53)), "nothing paid");
  }

  @Test
  void wellFormedAccountsOfBothKindsAreKeyedByCredential() {
    // (+) control: key (0xE0) and script (0xF1, network 1) accounts map to their credentials.
    TreasuryWithdrawals w =
        withdrawals(
            List.of(account(0xE0, 0x55), account(0xF1, 0x56), account(0xE0, 0x55)),
            List.of(1L, 2L, 3L));
    byte[] scriptHash = new byte[28];
    Arrays.fill(scriptHash, (byte) 0x56);
    assertEquals(
        Map.of(cred(0x55), 4L, new Credential(true, scriptHash), 2L),
        plan(w).withdrawalsByCredential());
  }
}
