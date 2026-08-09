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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Regression for #204 — a withdrawal must drain its reward account <b>exactly</b>.
 *
 * <p>bean ported cardano-ledger's {@code drainAccounts} (zero the named accounts) but not the
 * verifier upstream documents as mandatory before calling it
 * ({@code withdrawalsThatDoNotDrainAccounts}, reached via {@code
 * testIncompleteAndMissingWithdrawals}). Value conservation cannot substitute: it adds the
 * <em>tx-declared</em> withdrawal to both the consumed and produced sides, so a short withdrawal
 * balances trivially.
 *
 * <p>The consequence is state-dependent invalidity: a transaction admitted while it drained its
 * account exactly stops being valid the moment anything credits that account — most commonly the
 * epoch-boundary reward payout. Held in the mempool, it is later forged into a block that every
 * stock node rejects.
 *
 * <p>Upstream classification, transcribed:
 *
 * <ul>
 *   <li>unregistered account → {@code WithdrawalsMissingAccounts};
 *   <li>declared != live balance → {@code IncompleteWithdrawals}, {@code Mismatch(supplied,
 *       expected)};
 *   <li>equal → valid, <em>including</em> 0 from a registered 0-balance account (registration, not a
 *       non-zero balance, is the membership test).
 * </ul>
 */
class Regression_204_incomplete_withdrawal_drain {

  /** The balance the transaction was built to drain, before the boundary. */
  private static final long DRAINED_AT_BUILD = 30_817_759L;

  /** What the epoch boundary additionally credited, invalidating the held transaction. */
  private static final long BOUNDARY_CREDIT = 3_019_630L;

  private static final long AFTER_BOUNDARY = DRAINED_AT_BUILD + BOUNDARY_CREDIT;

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

  /**
   * A withdrawal-only transaction: one input funding the fee, one output, and a withdrawal of {@code
   * declared} from {@code account}. Value-conserving by construction for any {@code declared}, which
   * is precisely why conservation cannot catch a short withdrawal.
   */
  private static Transaction withdrawTx(byte[] account, long declared) {
    Transaction.Input in = new Transaction.Input(new byte[32], 0);
    long fee = 200_000L;
    long inputCoin = 2_000_000L;
    return new Transaction(
        new byte[32],
        List.of(in),
        List.of(new Transaction.Output(new byte[29], Transaction.Value.ada(inputCoin + declared - fee))),
        fee,
        declared,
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
        List.of(new Transaction.Withdrawal(account, declared)));
  }

  /** A validator over a single 2 ADA input, with {@code ls} wired as the reward-account view. */
  private static LedgerValidator validatorOver(LedgerState ls) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(new byte[32], 0), new UtxoEntry(2_000_000L, null, MultiAsset.EMPTY));
    LedgerValidator v = new LedgerValidator(utxo);
    v.setRewardAccounts(ls);
    return v;
  }

  /** A registered account holding {@code balance}. */
  private static LedgerState stateWith(int accountByte, long balance) {
    LedgerState ls = new LedgerState();
    ls.seedDelegations(Map.of(key(accountByte), new byte[28])); // registers the credential
    if (balance != 0L) {
      ls.seedRewards(Map.of(key(accountByte), balance));
    }
    return ls;
  }

  // -----------------------------------------------------------------------------------------
  // (1) NEGATIVE — the incident: valid at build time, invalid after the boundary credit.
  // -----------------------------------------------------------------------------------------

  @Test
  @DisplayName("(−) a withdrawal that no longer drains the account after an epoch credit is rejected")
  void boundaryCreditMakesAHeldWithdrawalIncomplete() {
    LedgerState ls = stateWith(0xAA, DRAINED_AT_BUILD);
    Transaction tx = withdrawTx(rewardAccount(0xAA), DRAINED_AT_BUILD);

    // Built against the pre-boundary balance it drains exactly — admitted, correctly.
    assertDoesNotThrow(
        () -> validatorOver(ls).applyTransaction(tx, new WitnessSet(List.of())),
        "drains the account exactly at build time");

    // The epoch boundary credits the account. The SAME transaction is now short by exactly the
    // credited amount, and the node rejects the block carrying it.
    LedgerState after = stateWith(0xAA, AFTER_BOUNDARY);
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> validatorOver(after).applyTransaction(tx, new WitnessSet(List.of())),
            "a withdrawal short of the live balance must be rejected, not forged");

    ConwayApplyTxErr.IncompleteWithdrawals err =
        assertInstanceOf(
            ConwayApplyTxErr.IncompleteWithdrawals.class,
            e.structuredError().orElseThrow(),
            "must map to the ledger's IncompleteWithdrawals, not a generic failure");
    assertEquals(1, err.withdrawals().size());
    // Upstream Mismatch order: supplied = what the tx declared, expected = the live balance.
    assertEquals(DRAINED_AT_BUILD, err.withdrawals().get(0).supplied(), "supplied = declared");
    assertEquals(AFTER_BOUNDARY, err.withdrawals().get(0).expected(), "expected = live balance");
  }

  // -----------------------------------------------------------------------------------------
  // (2) POSITIVE — unchanged reward state keeps the transaction valid and forgeable.
  // -----------------------------------------------------------------------------------------

  @Test
  @DisplayName("(+) unchanged reward state leaves an exactly-draining withdrawal valid")
  void unchangedStateKeepsTheWithdrawalValid() {
    LedgerState ls = stateWith(0xBB, DRAINED_AT_BUILD);
    Transaction tx = withdrawTx(rewardAccount(0xBB), DRAINED_AT_BUILD);
    assertDoesNotThrow(() -> validatorOver(ls).applyTransaction(tx, new WitnessSet(List.of())), "first validation");
    // Re-validating against the same untouched state must stay valid — the rule is not one-shot.
    assertDoesNotThrow(() -> validatorOver(ls).applyTransaction(tx, new WitnessSet(List.of())), "still valid");
  }

  @Test
  @DisplayName("(+) a 0 withdrawal from a REGISTERED 0-balance account is valid (registration is the test)")
  void zeroWithdrawalFromRegisteredEmptyAccountIsValid() {
    LedgerState ls = stateWith(0xCC, 0L); // registered, balance 0
    assertEquals(0L, ls.rewardBalanceOf(key(0xCC)));
    assertTrue(ls.isRegistered(key(0xCC)));
    assertDoesNotThrow(
        () -> validatorOver(ls).applyTransaction(withdrawTx(rewardAccount(0xCC), 0L), new WitnessSet(List.of())),
        "0 == 0 drains the account; a registered empty account is a legitimate target");
  }

  @Test
  @DisplayName("(−) any withdrawal from an UNREGISTERED account is missing-account, whatever the amount")
  void withdrawalFromUnregisteredAccountIsMissing() {
    LedgerState ls = stateWith(0xCC, 0L); // 0xDD is NOT registered
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> validatorOver(ls).applyTransaction(withdrawTx(rewardAccount(0xDD), 0L), new WitnessSet(List.of())),
            "an unregistered account is not a legitimate withdrawal target even for 0");
    assertInstanceOf(
        ConwayApplyTxErr.WithdrawalsMissingAccounts.class,
        e.structuredError().orElseThrow(),
        "unregistered => MissingAccounts, distinct from IncompleteWithdrawals");
  }

  // -----------------------------------------------------------------------------------------
  // (3) NEGATIVE — a transaction that drains the same account invalidates a held withdrawal.
  // -----------------------------------------------------------------------------------------

  @Test
  @DisplayName("(−) once another tx drains the account, a held withdrawal on it is no longer valid")
  void drainingTheAccountInvalidatesAHeldWithdrawalOnIt() {
    LedgerState ls = stateWith(0xEE, DRAINED_AT_BUILD);
    Transaction held = withdrawTx(rewardAccount(0xEE), DRAINED_AT_BUILD);
    assertDoesNotThrow(() -> validatorOver(ls).applyTransaction(held, new WitnessSet(List.of())), "valid while funded");

    // A confirmed transaction drains the account (bean's applyTransaction zeroes it, as upstream
    // drainAccounts does), so the held one now declares more than the account holds.
    ls.applyTransaction(withdrawTx(rewardAccount(0xEE), DRAINED_AT_BUILD));
    assertEquals(0L, ls.rewardBalanceOf(key(0xEE)), "account drained");

    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> validatorOver(ls).applyTransaction(held, new WitnessSet(List.of())),
            "the held withdrawal must be evicted, not retained");
    ConwayApplyTxErr.IncompleteWithdrawals err =
        assertInstanceOf(
            ConwayApplyTxErr.IncompleteWithdrawals.class, e.structuredError().orElseThrow());
    assertEquals(0L, err.withdrawals().get(0).expected(), "the account now holds nothing");
  }

  // -----------------------------------------------------------------------------------------
  // (4) ORDERING / ROLLBACK — accountsVersion must move on EVERY transition, forward and reverse.
  // -----------------------------------------------------------------------------------------

  @Test
  @DisplayName("accountsVersion advances on a reward change AND on the reorg that undoes it")
  void accountsVersionAdvancesOnBothDirections() {
    LedgerState ls = stateWith(0xF1, DRAINED_AT_BUILD);
    ls.enableJournal(2160);

    long atStart = ls.accountsVersion();

    ls.beginBlock(new LedgerPoint(1L, new byte[32]));
    ls.applyTransaction(withdrawTx(rewardAccount(0xF1), DRAINED_AT_BUILD)); // drains it
    long afterForward = ls.accountsVersion();
    assertNotEquals(atStart, afterForward, "a reward-balance change must advance the version");
    assertEquals(0L, ls.rewardBalanceOf(key(0xF1)), "drained");

    // The reorg restores the balance. If the version did NOT move here, a revalidation pass that
    // had already observed `afterForward` would conclude "unchanged state" and retain a
    // transaction whose validity has just flipped back — the exact stale-verdict window.
    ls.rollbackTo(new LedgerPoint(0L, new byte[32]));
    assertEquals(DRAINED_AT_BUILD, ls.rewardBalanceOf(key(0xF1)), "balance restored by the reorg");
    assertNotEquals(
        afterForward,
        ls.accountsVersion(),
        "the REVERSE transition must advance the version too, or revalidation skips a re-check");
  }

  // -----------------------------------------------------------------------------------------
  // FAIL-CLOSED — an unwired view must refuse withdrawals, never admit them unchecked.
  // -----------------------------------------------------------------------------------------

  @Test
  @DisplayName("(−) a withdrawal-bearing tx is refused when no reward-account view is wired")
  void withdrawalWithoutAnAccountViewFailsClosed() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(new byte[32], 0), new UtxoEntry(2_000_000L, null, MultiAsset.EMPTY));
    LedgerValidator unwired = new LedgerValidator(utxo); // no setRewardAccounts

    assertThrows(
        ValidationException.class,
        () -> unwired.applyTransaction(withdrawTx(rewardAccount(0xAA), DRAINED_AT_BUILD), new WitnessSet(List.of())),
        "an unenforceable rule must reject, never silently skip");
  }

  @Test
  @DisplayName("(+) a withdrawal-FREE tx is unaffected when no reward-account view is wired")
  void withdrawalFreeTxNeedsNoAccountView() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(new byte[32], 0), new UtxoEntry(2_000_000L, null, MultiAsset.EMPTY));
    LedgerValidator unwired = new LedgerValidator(utxo);
    Transaction noWithdrawal =
        new Transaction(
            new byte[32],
            List.of(new Transaction.Input(new byte[32], 0)),
            List.of(new Transaction.Output(new byte[29], Transaction.Value.ada(1_800_000L))),
            200_000L,
            0L,
            0L,
            Certificates.NONE);
    assertDoesNotThrow(
        () -> unwired.applyTransaction(noWithdrawal, new WitnessSet(List.of())),
        "the fail-closed guard must not disturb the withdrawal-free majority");
  }
}
