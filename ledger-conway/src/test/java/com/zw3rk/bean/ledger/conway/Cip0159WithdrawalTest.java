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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LedgerValidator.WithdrawalRule;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * CIP-0159 (cardano-ledger #6329) under {@link LeiosPrototype#W51}: a Plutus-legacy top-level
 * transaction may declare a <b>zero</b> withdrawal from a registered reward account without
 * draining it, while every non-zero amount must still drain exactly. Below W51 the legacy rule
 * stays {@link WithdrawalRule#EXACT_DRAIN}, so the same zero withdrawal is refused.
 *
 * <p>The selection between the rules (legacy mode under an explicit generation) is exercised
 * end-to-end by the Dijkstra validator test; here the rule itself, its application arithmetic
 * (pass overlay and live ledger state), and the #6326 indefinite-bytestring switch are pinned.
 */
final class Cip0159WithdrawalTest {

  private static final long BALANCE = 5_000_000L;
  private static final Credential ACCOUNT = Credential.keyHash(filled(28, 0xAA));

  // ---- the rule itself ------------------------------------------------------------------------

  /** (+) Zero passes against any balance (here: 1 lovelace direct-deposited); full drain passes. */
  @Test
  void zeroOrExactDrainAcceptsZeroAndFullWithdrawal() {
    assertDoesNotThrow(
        () ->
            LedgerValidator.requireWithdrawals(
                withdrawing(0L), accounts(ACCOUNT, 1L), WithdrawalRule.ZERO_OR_EXACT_DRAIN),
        "a zero withdrawal from an account holding 1 lovelace is a no-op under CIP-0159");
    assertDoesNotThrow(
        () ->
            LedgerValidator.requireWithdrawals(
                withdrawing(0L), accounts(ACCOUNT, 0L), WithdrawalRule.ZERO_OR_EXACT_DRAIN));
    assertDoesNotThrow(
        () ->
            LedgerValidator.requireWithdrawals(
                withdrawing(BALANCE), accounts(ACCOUNT, BALANCE), WithdrawalRule.ZERO_OR_EXACT_DRAIN),
        "the exact drain the legacy rule always accepted still passes");
  }

  /** (−) A partial non-zero withdrawal, and one above the balance, fail as incomplete. */
  @Test
  void zeroOrExactDrainRejectsPartialAndExcessiveWithdrawals() {
    for (long coin : new long[] {1L, BALANCE - 1, BALANCE + 1}) {
      ValidationException refused =
          assertThrows(
              ValidationException.class,
              () ->
                  LedgerValidator.requireWithdrawals(
                      withdrawing(coin),
                      accounts(ACCOUNT, BALANCE),
                      WithdrawalRule.ZERO_OR_EXACT_DRAIN),
              "coin " + coin);
      assertInstanceOf(
          ConwayApplyTxErr.IncompleteWithdrawals.class,
          refused.structuredError().orElse(null),
          refused.getMessage() + " (same verdict EXACT_DRAIN gives, never ExceededBalances)");
    }
  }

  /** (−) Zero from an unregistered account is still a missing-account failure. */
  @Test
  void zeroOrExactDrainRejectsUnregisteredAccount() {
    // Queried (covered) but absent from the registered balances: unregistered, not unknown.
    RewardAccountView.Accounts unregistered =
        new RewardAccountView.Accounts(Set.of(ACCOUNT), Map.of(), 1L);
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                LedgerValidator.requireWithdrawals(
                    withdrawing(0L), unregistered, WithdrawalRule.ZERO_OR_EXACT_DRAIN));
    assertInstanceOf(
        ConwayApplyTxErr.WithdrawalsMissingAccounts.class,
        refused.structuredError().orElse(null),
        refused.getMessage());
  }

  /** (−) The same zero withdrawal under the pre-W51 legacy rule (EXACT_DRAIN) is refused. */
  @Test
  void exactDrainStillRejectsZeroAgainstANonZeroBalance() {
    assertThrows(
        ValidationException.class,
        () ->
            LedgerValidator.requireWithdrawals(
                withdrawing(0L), accounts(ACCOUNT, BALANCE), WithdrawalRule.EXACT_DRAIN));
  }

  // ---- application arithmetic: a zero withdrawal deducts zero --------------------------------

  /** (+) The pass overlay subtracts the declared amount under W51: 0 leaves the balance intact. */
  @Test
  void overlayRetainsTheBalanceAfterAZeroWithdrawalUnderW51() {
    RewardAccountView.Overlay overlay = overlay(ACCOUNT, 1L);
    overlay.applyValidated(withdrawing(0L));
    assertEquals(1L, overlay.balanceOf(ACCOUNT), "never wiped to 0 when declared == 0");

    RewardAccountView.Overlay drained = overlay(ACCOUNT, BALANCE);
    drained.applyValidated(withdrawing(BALANCE));
    assertEquals(0L, drained.balanceOf(ACCOUNT), "a full withdrawal still drains to 0");
  }

  /** (+) The live ledger-state fold likewise: subtract-declared under W51, so 0 deducts 0. */
  @Test
  void ledgerStateRetainsTheBalanceAfterAZeroWithdrawalUnderW51() {
    LedgerState state = new LedgerState();
    state.setLeiosPrototype(LeiosPrototype.W51);
    state.seedRewards(Map.of(ACCOUNT, 1L));
    state.applyTransaction(withdrawing(0L));
    assertEquals(1L, state.rewardBalanceOf(ACCOUNT));

    LedgerState drained = new LedgerState();
    drained.setLeiosPrototype(LeiosPrototype.W51);
    drained.seedRewards(Map.of(ACCOUNT, BALANCE));
    drained.applyTransaction(withdrawing(BALANCE));
    assertEquals(0L, drained.rewardBalanceOf(ACCOUNT));
  }

  // ---- #6326: indefinite byte strings ----------------------------------------------------------

  /** (+) W51 refuses indefinite-length byte strings; every earlier generation still accepts. */
  @Test
  void w51RefusesIndefiniteByteStringsAndEarlierGenerationsAccept() {
    assertFalse(LeiosPrototype.W51.acceptsIndefiniteByteStrings(), "cardano-ledger #6326");
    assertTrue(LeiosPrototype.W49.acceptsIndefiniteByteStrings(), "Musashi W49 is unchanged");
    assertTrue(LeiosPrototype.W42.acceptsIndefiniteByteStrings());
    assertTrue(LeiosPrototype.NONE.acceptsIndefiniteByteStrings());
    assertTrue(LeiosPrototype.W51.atLeast(LeiosPrototype.W49), "W51 inherits every W49 rule");
    assertTrue(LeiosPrototype.W51.atLeast(LeiosPrototype.W42));
    assertFalse(LeiosPrototype.W49.atLeast(LeiosPrototype.W51));
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static RewardAccountView.Accounts accounts(Credential registered, long balance) {
    return new RewardAccountView.Accounts(Set.of(registered), Map.of(registered, balance), 1L);
  }

  /** A pass overlay that folds withdrawals as W51 does: it subtracts the declared amount. */
  private static RewardAccountView.Overlay overlay(Credential account, long balance) {
    RewardAccountView.Overlay overlay = new RewardAccountView.Overlay(accounts(account, balance));
    overlay.setWithdrawalPrototype(LeiosPrototype.W51);
    return overlay;
  }

  private static byte[] rewardAccount() {
    byte[] account = new byte[29];
    account[0] = (byte) 0xE1; // key credential, mainnet
    System.arraycopy(ACCOUNT.hash(), 0, account, 1, 28);
    return account;
  }

  /** A minimal transaction withdrawing {@code coin} from {@link #ACCOUNT}; nothing else to judge. */
  private static Transaction withdrawing(long coin) {
    return new Transaction(
        filled(32, 0x5A),
        List.of(),
        List.of(),
        0,
        coin,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        -1,
        List.of(),
        List.of(new Transaction.Withdrawal(rewardAccount(), coin)),
        List.of(),
        false,
        Governance.TxGovernance.EMPTY);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
