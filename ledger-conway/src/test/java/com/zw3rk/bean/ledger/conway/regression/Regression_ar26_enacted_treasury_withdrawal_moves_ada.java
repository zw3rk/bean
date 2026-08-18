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

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * BEAN-AR-20260818-26 — an ENACTED {@code TreasuryWithdrawals} must actually move ADA.
 *
 * <p>bean tracked neither half: {@code RatifyLoop} treats the action as inert because it changes no
 * served pparam, and no boundary code touched {@link Pots#treasury} or the targets' reward balances.
 * So the tracked treasury overstated by every enacted withdrawal, permanently, and the withdrawn ADA
 * never reached anyone.
 *
 * <p>Upstream at bean's pinned rev {@code 9edd1c66} ({@code Conway/Rules/Enact.hs:97-103}) debits
 * the treasury by the TOTAL and keys the withdrawals by the account's credential with the network id
 * stripped.
 */
final class Regression_ar26_enacted_treasury_withdrawal_moves_ada {

  private static Credential cred(int fill) {
    byte[] h = new byte[28];
    Arrays.fill(h, (byte) fill);
    return Credential.keyHash(h);
  }

  /** A 29-byte CIP-19 reward account (type nibble 14 = key credential, network 0) over {@code c}. */
  private static byte[] rewardAccount(int fill) {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0;
    Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  /**
   * A tag-0 stake registration. The {@code ordered} list is the load-bearing one — {@code
   * applyStakeCerts} walks it, not the per-kind lists, so a helper that fills only
   * {@code stakeRegistrations} applies nothing at all.
   */
  private static StakeDelegationCerts.TxStakeCerts registrationOnly(Credential c) {
    return new StakeDelegationCerts.TxStakeCerts(
        List.of(),
        List.of(c),
        List.of(),
        List.of(),
        List.of(),
        Map.of(),
        List.of(),
        List.of(new StakeDelegationCerts.StakeRegistration(c, java.util.OptionalLong.empty())));
  }

  @Test
  void aRegisteredTargetIsPaidAndTheTreasuryIsDebited() {
    LedgerState ls = new LedgerState();
    ls.seedPots(new Pots(1_000_000L, 5_000_000L, 0L));
    Credential target = cred(0x21);
    ls.applyStakeCerts(registrationOnly(target));

    ls.applyEnactedTreasuryWithdrawals(List.of(rewardAccount(0x21)), List.of(400_000L));

    assertEquals(
        600_000L,
        ls.pots().orElseThrow().treasury(),
        "the treasury must be debited by the withdrawal — it used to overstate forever");
    assertEquals(
        400_000L, ls.rewardBalanceOf(target), "the withdrawal must reach its reward account");
    assertEquals(
        5_000_000L, ls.pots().orElseThrow().reserves(), "reserves are not involved");
  }

  @Test
  void anUnregisteredTargetLeavesTheTreasuryWhole() {
    // ADA conservation in bean's own books. Debiting without crediting would have been the worse
    // half-fix: a correct-looking treasury with the withdrawn ADA gone from the ledger entirely.
    LedgerState ls = new LedgerState();
    ls.seedPots(new Pots(1_000_000L, 0L, 0L));

    ls.applyEnactedTreasuryWithdrawals(List.of(rewardAccount(0x99)), List.of(250_000L));

    assertEquals(
        1_000_000L,
        ls.pots().orElseThrow().treasury(),
        "an unclaimable withdrawal returns to the treasury; the ADA must not vanish");
    assertEquals(0L, ls.rewardBalanceOf(cred(0x99)), "and it is not credited to a non-account");
  }

  @Test
  void theTreasuryIsDebitedByTheTotalAcrossEveryTarget() {
    LedgerState ls = new LedgerState();
    ls.seedPots(new Pots(1_000_000L, 0L, 0L));
    Credential a = cred(0x31);
    Credential b = cred(0x32);
    ls.applyStakeCerts(registrationOnly(a));
    ls.applyStakeCerts(registrationOnly(b));

    ls.applyEnactedTreasuryWithdrawals(
        List.of(rewardAccount(0x31), rewardAccount(0x32)), List.of(100_000L, 250_000L));

    assertEquals(650_000L, ls.pots().orElseThrow().treasury(), "debited by the sum, not one entry");
    assertEquals(100_000L, ls.rewardBalanceOf(a), "first target paid");
    assertEquals(250_000L, ls.rewardBalanceOf(b), "second target paid");
  }

  @Test
  void anEmptyOrZeroWithdrawalMovesNothing() {
    LedgerState ls = new LedgerState();
    ls.seedPots(new Pots(1_000_000L, 0L, 0L));
    ls.applyEnactedTreasuryWithdrawals(List.of(), List.of());
    ls.applyEnactedTreasuryWithdrawals(List.of(rewardAccount(0x41)), List.of(0L));
    assertEquals(1_000_000L, ls.pots().orElseThrow().treasury(), "nothing to move, nothing moved");
  }
}
