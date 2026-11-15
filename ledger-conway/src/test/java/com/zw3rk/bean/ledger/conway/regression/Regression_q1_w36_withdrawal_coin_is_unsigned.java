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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LedgerValidator.WithdrawalRule;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Q1: under {@code prototype-2026w36} a withdrawal whose coin is {@code 2^63} or more exceeds every
 * account balance and is refused.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: {@code withdrawalsThatExceedAccountBalance}
 * ({@code libs/cardano-ledger-core/src/Cardano/Ledger/State/Account.hs:219-229}) keeps every
 * withdrawal whose {@code withdrawalAmount > balance}, and Dijkstra's ENTITIES rule fails them as
 * {@code ExceededBalancesInWithdrawals} for a transaction that is not in Plutus legacy mode ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Entities.hs:345-351}). A {@code Coin} is
 * decoded from a {@code Word64} into an unbounded {@code Integer} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:108-109}), so the comparison is over the
 * whole unsigned range. The relays' {@code cardano-ledger-conway-1.22.1.0} has no partial
 * withdrawal: it judges every withdrawal by exact drain ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Certs.hs:236}), which refuses such a coin too.
 *
 * <p>bean holds a coin in a {@code long} and compared the two as signed values, so a coin of {@code
 * 2^64 - 1} read as {@code -1} and passed against any balance. Conservation then counted its
 * unsigned magnitude as consumed, and the account fold subtracted the negative coin.
 */
final class Regression_q1_w36_withdrawal_coin_is_unsigned {

  private static final long BALANCE = 5_000_000L;
  private static final long INPUT_COIN = 2_000_000L;

  private static final Transaction.Input SPENT = input(0x01);
  private static final Credential ACCOUNT = Credential.keyHash(filled(28, 0xAA));

  // ---- the defect ---------------------------------------------------------------------------

  /** (−) The rule itself: a coin past {@code 2^63} is above an empty and a funded account. */
  @Test
  void aCoinPastInt64ExceedsEveryBalance() {
    for (long coin : new long[] {-1L, Long.MIN_VALUE, Long.MIN_VALUE + BALANCE}) {
      for (long balance : new long[] {0L, BALANCE, Long.MAX_VALUE}) {
        ValidationException refused =
            assertThrows(
                ValidationException.class,
                () ->
                    LedgerValidator.requireWithdrawals(
                        withdrawing(coin, List.of(), 0),
                        accounts(balance),
                        WithdrawalRule.UP_TO_BALANCE),
                "coin " + Long.toUnsignedString(coin) + " against " + balance);
        ConwayApplyTxErr.ExceededBalancesInWithdrawals failure =
            assertInstanceOf(
                ConwayApplyTxErr.ExceededBalancesInWithdrawals.class,
                refused.structuredError().orElse(null),
                refused.getMessage());
        assertEquals(1, failure.withdrawals().size());
        assertEquals(coin, failure.withdrawals().get(0).supplied());
        assertEquals(balance, failure.withdrawals().get(0).expected());
      }
    }
  }

  /**
   * (−) The whole transaction: it withdraws {@code 2^64 - 1}, pays two outputs of {@code 2^63 - 1}
   * and a fee of the input plus one, so consumed equals produced.
   */
  @Test
  void aW36TransactionThatBalancesAgainstSuchAWithdrawalIsRefused() {
    RewardAccountView.Overlay overlay = overlay(BALANCE);
    LedgerValidator validator = w36Validator(overlay);
    Transaction tx =
        withdrawing(-1L, List.of(output(Long.MAX_VALUE), output(Long.MAX_VALUE)), INPUT_COIN + 1);

    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validator.applyTransaction(tx, new WitnessSet(List.of())));
    assertInstanceOf(
        ConwayApplyTxErr.ExceededBalancesInWithdrawals.class,
        refused.structuredError().orElse(null),
        refused.getMessage());
    assertTrue(validator.contains(SPENT), "a refused transaction spends nothing");
    assertEquals(BALANCE, overlay.balanceOf(ACCOUNT), "and leaves the account as it was");
  }

  // ---- the valid neighbours -----------------------------------------------------------------

  /** (+) A withdrawal of nothing, of part and of all of the balance still applies under w36. */
  @Test
  void aW36WithdrawalUpToTheBalanceStillApplies() {
    for (long coin : new long[] {0L, 1L, BALANCE - 1, BALANCE}) {
      RewardAccountView.Overlay overlay = overlay(BALANCE);
      LedgerValidator validator = w36Validator(overlay);
      Transaction tx = withdrawing(coin, List.of(output(INPUT_COIN + coin)), 0);
      assertDoesNotThrow(
          () -> validator.applyTransaction(tx, new WitnessSet(List.of())), "coin " + coin);
      assertFalse(validator.contains(SPENT));
      assertEquals(BALANCE - coin, overlay.balanceOf(ACCOUNT));
    }
  }

  /** (+) One lovelace above the balance is refused as before; the bound itself did not move. */
  @Test
  void oneLovelaceAboveTheBalanceIsStillRefused() {
    assertThrows(
        ValidationException.class,
        () ->
            LedgerValidator.requireWithdrawals(
                withdrawing(BALANCE + 1, List.of(), 0),
                accounts(BALANCE),
                WithdrawalRule.UP_TO_BALANCE));
    assertDoesNotThrow(
        () ->
            LedgerValidator.requireWithdrawals(
                withdrawing(BALANCE, List.of(), 0),
                accounts(BALANCE),
                WithdrawalRule.UP_TO_BALANCE));
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static RewardAccountView.Accounts accounts(long balance) {
    return new RewardAccountView.Accounts(Set.of(ACCOUNT), Map.of(ACCOUNT, balance), 1L);
  }

  /** A pass overlay that folds a withdrawal as {@code prototype-2026w36} does: it subtracts. */
  private static RewardAccountView.Overlay overlay(long balance) {
    RewardAccountView.Overlay overlay = new RewardAccountView.Overlay(accounts(balance));
    overlay.setWithdrawalPrototype(LeiosPrototype.W42);
    return overlay;
  }

  /** A validator with no protocol parameters, armed for {@code prototype-2026w36}. */
  private static LedgerValidator w36Validator(RewardAccountView.Overlay overlay) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, UtxoEntry.ofCoin(INPUT_COIN));
    LedgerValidator validator = new LedgerValidator(utxo);
    validator.setWithdrawalPrototype(LeiosPrototype.W42);
    validator.pinAccounts(overlay);
    return validator;
  }

  private static byte[] rewardAccount() {
    byte[] account = new byte[29];
    account[0] = (byte) 0xE1; // key credential, mainnet
    System.arraycopy(ACCOUNT.hash(), 0, account, 1, 28);
    return account;
  }

  /** Spends {@link #SPENT} and withdraws {@code coin} from {@link #ACCOUNT}; no script anywhere. */
  private static Transaction withdrawing(long coin, List<Transaction.Output> outputs, long fee) {
    return new Transaction(
        filled(32, 0x5A),
        List.of(SPENT),
        outputs,
        fee,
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

  private static Transaction.Output output(long coin) {
    return new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(coin));
  }

  private static Transaction.Input input(int fill) {
    return new Transaction.Input(filled(32, fill), 0);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
