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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Finding 2, test 10 — a PASS over two withdrawals from one account must SEQUENCE the remainder.
 *
 * <p>Upstream applies a transaction's withdrawals into the account state the next transaction meets
 * ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Entities.hs:294}, {@code certDStateL
 * . accountsL %~ applyWithdrawals withdrawals}, feeding CERTS and then the LEDGER result) — with
 * {@code applyWithdrawals} SUBTRACTING rather than the old {@code drainAccounts} zeroing. So of two
 * closure transactions each withdrawing part of one 100-lovelace account, the second must be judged
 * against the 60 the first left behind: 60 passes, 61 does not.
 *
 * <p>Two distinct defects are pinned here, and only the pair is sufficient:
 *
 * <ul>
 *   <li><b>Zeroing instead of subtracting</b> — the second transaction is judged against 0 and a
 *       perfectly valid withdrawal is refused (and, on the fold side, σ drifts low);
 *   <li><b>Reading {@code base.balanceOf} instead of the overlay-aware {@code balanceOf}</b> — both
 *       transactions subtract from the ORIGINAL balance, so 61 would also "pass" and the pass would
 *       build a block the network invalidates.
 * </ul>
 */
final class Regression_w36_overlay_sequencing {

  private static final Credential ACCOUNT = Credential.keyHash(filled(28, 0x11));
  private static final long BALANCE = 100L;

  @Test
  void theSecondWithdrawalSeesTheRemainderTheFirstLeft() {
    RewardAccountView.Overlay pass = w36Pass();

    Transaction first = withdrawing(0xA1, 40L);
    assertDoesNotThrow(
        () ->
            LedgerValidator.requireWithdrawals(
                first, pass, LedgerValidator.WithdrawalRule.UP_TO_BALANCE));
    pass.applyValidated(first);

    assertEquals(
        60L,
        pass.balanceOf(ACCOUNT),
        "the overlay must subtract the declared 40, not zero the account");

    Transaction second = withdrawing(0xA2, 60L);
    assertDoesNotThrow(
        () ->
            LedgerValidator.requireWithdrawals(
                second, pass, LedgerValidator.WithdrawalRule.UP_TO_BALANCE),
        "60 is exactly what the account still holds, so it is admissible");
    pass.applyValidated(second);
    assertEquals(0L, pass.balanceOf(ACCOUNT));
  }

  @Test
  void oneLovelaceMoreThanTheRemainderIsRejectedAgainstTheSEQUENCEDBalance() {
    RewardAccountView.Overlay pass = w36Pass();

    Transaction first = withdrawing(0xA1, 40L);
    LedgerValidator.requireWithdrawals(first, pass, LedgerValidator.WithdrawalRule.UP_TO_BALANCE);
    pass.applyValidated(first);

    Transaction second = withdrawing(0xA2, 61L);
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () ->
                LedgerValidator.requireWithdrawals(
                    second, pass, LedgerValidator.WithdrawalRule.UP_TO_BALANCE),
            "reading the BASE balance here would admit 61 against an account holding 60");
    ConwayApplyTxErr.ExceededBalancesInWithdrawals err =
        assertInstanceOf(
            ConwayApplyTxErr.ExceededBalancesInWithdrawals.class,
            rejected.structuredError().orElseThrow());
    assertEquals(
        60L,
        err.withdrawals().get(0).expected(),
        "the reported balance must be the SEQUENCED one (60), not the pass's opening 100");
  }

  @Test
  void anUnsignedHugeWithdrawalCoinClampsToZeroInsteadOfCrediting() {
    RewardAccountView.Overlay pass = w36Pass();

    pass.applyValidated(withdrawing(0xA3, -100L));
    assertEquals(
        0L,
        pass.balanceOf(ACCOUNT),
        "a coin in [2^63, 2^64) is an unsigned huge declare, not a -100 credit: the overlay"
            + " must clamp to 0 instead of manufacturing +100 lovelace");
  }

  @Test
  void aW35PassStillZeroesTheAccount() {
    RewardAccountView.Overlay pass = pass(LeiosPrototype.NONE);

    Transaction first = withdrawing(0xA1, BALANCE);
    LedgerValidator.requireWithdrawals(first, pass, LedgerValidator.WithdrawalRule.EXACT_DRAIN);
    pass.applyValidated(first);

    assertEquals(
        0L,
        pass.balanceOf(ACCOUNT),
        "w35/Conway keep upstream drainAccounts — this change must leave them byte-identical");
  }

  // ---- fixtures -------------------------------------------------------------

  private static RewardAccountView.Overlay w36Pass() {
    return pass(LeiosPrototype.W42);
  }

  private static RewardAccountView.Overlay pass(LeiosPrototype prototype) {
    RewardAccountView.Overlay overlay =
        LedgerValidator.openAccountsPass(
            registeredAccounts(Map.of(ACCOUNT, BALANCE)),
            List.of(withdrawing(0xA1, 1L), withdrawing(0xA2, 1L)));
    overlay.setWithdrawalPrototype(prototype);
    return overlay;
  }

  private static Transaction withdrawing(int idByte, long coin) {
    byte[] account = new byte[29];
    account[0] = (byte) 0xE0;
    System.arraycopy(ACCOUNT.hash(), 0, account, 1, 28);
    return new Transaction(
        filled(32, idByte),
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
        -1,
        List.of(),
        List.of(new Transaction.Withdrawal(account, coin)));
  }

  private static RewardAccountView registeredAccounts(Map<Credential, Long> balances) {
    return new RewardAccountView() {
      @Override
      public Accounts lookup(Collection<Credential> credentials) {
        LinkedHashSet<Credential> queried = new LinkedHashSet<>();
        Map<Credential, Long> resolved = new HashMap<>();
        for (Credential c : credentials) {
          if (c == null) {
            continue;
          }
          queried.add(c);
          Long balance = balances.get(c);
          if (balance != null) {
            resolved.put(c, balance);
          }
        }
        return new Accounts(queried, resolved, 1L);
      }

      @Override
      public long accountsVersion() {
        return 1L;
      }
    };
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
