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

import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * GL7 (diagnostic): {@link LedgerState#withdrawalMismatches} counts every withdrawal whose declared
 * amount is not the balance the fold holds for its account, on the drain-the-account path of every
 * generation below W42, and {@link LedgerState#withdrawalMismatchDelta} sums declared less held.
 * The fold had no such count, so a reward balance that differed from the chain's showed only later,
 * as a wrong pot.
 *
 * <p>The rule the count reads, cardano-ledger {@code a8202cd7f3}: a withdrawal must drain its
 * account exactly ({@code withdrawalsThatDoNotDrainAccounts}, {@code withdrawalAmount ==
 * fromCompact (account ^. balanceAccountStateL)}, {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/State/Account.hs:203-217}), refused as {@code
 * ShelleyIncompleteWithdrawals} before Conway ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ledger.hs:366-374}) and {@code
 * WithdrawalsNotInRewardsCERTS} in Conway ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Certs.hs:240-242}). On a validated chain every
 * withdrawal declares the chain's balance, so the count is zero exactly when the fold's balances
 * are the chain's at every withdrawal. W42 subtracts the declared amount instead (Dijkstra's {@code
 * applyWithdrawals}); there a partial withdrawal is legal and not counted.
 */
final class Regression_gl7_a_withdrawal_that_does_not_drain_its_account_is_counted {

  private static final Credential ACCOUNT = Credential.keyHash(filled(28, 0x11));
  private static final long BALANCE = 250_000L;

  // ---- fails before the fix ------------------------------------------------------------------

  /** Declared below and above the held balance: each is one mismatch, signed declared - held. */
  @Test
  void aWithdrawalOtherThanTheHeldBalanceIsCounted() {
    LedgerState below = seeded(LeiosPrototype.NONE);
    below.applyTransaction(withdrawing(100_000L));
    assertEquals(1L, below.withdrawalMismatches());
    assertEquals(100_000L - BALANCE, below.withdrawalMismatchDelta());
    assertEquals(0L, below.rewardBalanceOf(ACCOUNT), "the account is drained all the same");

    LedgerState above = seeded(LeiosPrototype.NONE);
    above.applyTransaction(withdrawing(BALANCE + 7L));
    above.applyTransaction(withdrawing(3L));
    assertEquals(2L, above.withdrawalMismatches());
    assertEquals(7L + 3L, above.withdrawalMismatchDelta());
  }

  /**
   * A dry run (a view over a closure) counts inside the run and puts the count back after it, as it
   * puts the balance back.
   */
  @Test
  void aDryRunCountsNothing() {
    LedgerState state = seeded(LeiosPrototype.NONE);
    state.enableJournal(10);

    long inside =
        state
            .dryRun(
                () -> state.applyTransaction(withdrawing(100_000L)), state::withdrawalMismatches)
            .orElseThrow();

    assertEquals(0L, state.withdrawalMismatches());
    assertEquals(0L, state.withdrawalMismatchDelta());
    assertEquals(BALANCE, state.rewardBalanceOf(ACCOUNT));
    assertEquals(1L, inside, "inside the run the mismatch is counted");
  }

  // ---- the neighbours ------------------------------------------------------------------------

  /** A withdrawal of exactly the held balance is no mismatch, nor is a zero one of an empty one. */
  @Test
  void anExactWithdrawalIsNotCounted() {
    LedgerState state = seeded(LeiosPrototype.NONE);
    state.applyTransaction(withdrawing(BALANCE));
    state.applyTransaction(withdrawing(0L));

    assertEquals(0L, state.withdrawalMismatches());
    assertEquals(0L, state.withdrawalMismatchDelta());
    assertEquals(0L, state.rewardBalanceOf(ACCOUNT));
  }

  /** From W42 a withdrawal subtracts what it declares: a partial one is legal and not counted. */
  @Test
  void aPartialWithdrawalFromW42IsNotCounted() {
    LedgerState state = seeded(LeiosPrototype.W42);
    state.applyTransaction(withdrawing(100_000L));

    assertEquals(0L, state.withdrawalMismatches());
    assertEquals(BALANCE - 100_000L, state.rewardBalanceOf(ACCOUNT));
  }

  // ---- fixtures ------------------------------------------------------------------------------

  private static LedgerState seeded(LeiosPrototype prototype) {
    LedgerState state = new LedgerState();
    state.setWithdrawalPrototype(prototype);
    state.seedRewards(Map.of(ACCOUNT, BALANCE));
    return state;
  }

  /** A transaction whose only account effect is a withdrawal of {@code coin} from the account. */
  private static Transaction withdrawing(long coin) {
    byte[] account = new byte[29];
    account[0] = (byte) 0xE0;
    System.arraycopy(ACCOUNT.hash(), 0, account, 1, 28);
    return new Transaction(
        filled(32, 0xAB),
        List.of(),
        List.of(),
        0L,
        coin,
        0L,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        com.zw3rk.bean.ledger.conway.MultiAsset.EMPTY,
        List.of(),
        -1,
        -1,
        List.of(),
        List.of(new Transaction.Withdrawal(account, coin)));
  }

  private static byte[] filled(int length, int value) {
    byte[] bytes = new byte[length];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
