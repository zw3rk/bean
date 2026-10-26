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
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Finding 2, test 9 — the σ FOLD must SUBTRACT the declared withdrawal under {@code
 * prototype-2026w36}, not zero the account.
 *
 * <p>cardano-ledger {@code 1587f21a7d1306dc590c2749a5c66232ef66aad0} applies a Dijkstra
 * transaction's withdrawals with {@code applyWithdrawals} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/State/Account.hs:284-292}):
 *
 * <pre>
 *   applyWithdrawals (Withdrawals wdrls) =
 *     updateAccountBalances
 *       (\amount account -&gt; subtractCompactCoin amount (account ^. balanceAccountStateL))
 *       wdrls
 * </pre>
 *
 * invoked from the new ENTITIES rule ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Entities.hs:294}) in place of the old
 * zero-out {@code drainAccounts}. Conway is untouched and still zeroes ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:403} at the same revision).
 *
 * <p>This is the half that must land first. With the rule relaxed but the fold still zeroing, a
 * partial withdrawal is accepted and then <em>manufactures</em> an understated balance — the very
 * next transaction on that account is judged against 0, and the reward half of σ (which drives
 * leader election and the stake-selected Leios committee roster) drifts permanently low.
 *
 * <p>The clamp is not decoration either. Upstream's {@code subtractCompactCoin} ({@code
 * Coin.hs:211-218}) is an unguarded Word64 subtraction that WRAPS, safe only because upstream
 * validated the same accounts first. Bean's certificate-authority fold deliberately folds certified
 * closures whose local verdict it disputes, so bean CAN reach the underflow — an unclamped
 * subtraction would turn a 1-lovelace overdraw into a ~1.8e19 balance, a wrong σ, and a wrong
 * committee.
 */
final class Regression_w36_withdrawal_fold_subtracts {

  private static final Credential ACCOUNT = Credential.keyHash(filled(28, 0x11));
  private static final long BALANCE = 250_000L;
  private static final long DECLARED = 100_000L;

  // ---- (+) w36 subtracts the declared amount --------------------------------

  @Test
  void aW36FoldSubtractsTheDeclaredWithdrawal() {
    LedgerState state = seeded(LeiosPrototype.W42);
    state.applyTransaction(withdrawing(DECLARED));
    assertEquals(
        BALANCE - DECLARED,
        state.rewardBalanceOf(ACCOUNT),
        "applyWithdrawals subtracts the declared amount (Account.hs:284-292); zeroing here"
            + " understates the reward half of σ after every partial withdrawal");
  }

  // ---- (−) Conway / w35 must stay byte-identical ----------------------------

  @Test
  void aW35FoldStillZeroesTheAccount() {
    LedgerState state = seeded(LeiosPrototype.NONE);
    state.applyTransaction(withdrawing(DECLARED));
    assertEquals(
        0L,
        state.rewardBalanceOf(ACCOUNT),
        "w35/Conway still apply drainAccounts (Conway Rules/Ledger.hs:403) — this change must not"
            + " touch either");
  }

  @Test
  void aW36FoldOfAnExactDrainIsIndistinguishableFromZeroing() {
    LedgerState state = seeded(LeiosPrototype.W42);
    state.applyTransaction(withdrawing(BALANCE));
    assertEquals(
        0L,
        state.rewardBalanceOf(ACCOUNT),
        "subtract-declared == zero-out for every chain-valid legacy transaction, which is why a"
            + " w36-armed process folding Conway-era history cannot corrupt it");
  }

  // ---- the clamp ------------------------------------------------------------

  @Test
  void anOverdrawIsClampedToZeroAndCounted() {
    LedgerState state = seeded(LeiosPrototype.W42);
    state.applyTransaction(withdrawing(BALANCE + 1_000L));
    assertEquals(
        0L,
        state.rewardBalanceOf(ACCOUNT),
        "an unguarded Word64 subtraction would wrap to ~1.8e19 here and poison σ");
    assertEquals(
        1L,
        state.withdrawalOverdrawals(),
        "the clamp is a state-divergence signal, so it must be counted, not swallowed");
  }

  @Test
  void anUnsignedHugeWithdrawalCoinClampsToPriorAndCountsTheOverdraw() {
    LedgerState state = seeded(LeiosPrototype.W42);
    state.applyTransaction(withdrawing(-100L));
    assertEquals(
        0L,
        state.rewardBalanceOf(ACCOUNT),
        "a coin in [2^63, 2^64) is an unsigned huge declare, not a -100 credit: the fold must"
            + " clamp to the prior balance instead of manufacturing +100 lovelace");
    assertEquals(
        1L,
        state.withdrawalOverdrawals(),
        "the unsigned-huge declare exceeds the held balance, so it counts as an overdraw");
  }

  @Test
  void aHealthyFoldCountsNoOverdraws() {
    LedgerState state = seeded(LeiosPrototype.W42);
    state.applyTransaction(withdrawing(DECLARED));
    assertEquals(0L, state.withdrawalOverdrawals());
  }

  // ---- reorg undo -----------------------------------------------------------

  @Test
  void aReorgRestoresTheBalanceExactlyUnderW36() {
    LedgerState state = seeded(LeiosPrototype.W42);
    state.enableJournal(10);
    state.beginBlock(new LedgerPoint(10L, filled(32, 0x01)));
    state.applyTransaction(withdrawing(DECLARED));
    state.commitBlock();
    assertEquals(BALANCE - DECLARED, state.rewardBalanceOf(ACCOUNT));

    state.rollbackTo(new LedgerPoint(5L, filled(32, 0x02)));
    assertEquals(
        BALANCE,
        state.rewardBalanceOf(ACCOUNT),
        "the undo must restore the pre-block balance exactly — a journal that records a delta the"
            + " fold did not actually apply reconstructs a balance that never existed");
  }

  @Test
  void aReorgRestoresTheBalanceExactlyAfterAClampedOverdraw() {
    LedgerState state = seeded(LeiosPrototype.W42);
    state.enableJournal(10);
    state.beginBlock(new LedgerPoint(10L, filled(32, 0x01)));
    state.applyTransaction(withdrawing(BALANCE + 1_000L));
    state.commitBlock();
    assertEquals(0L, state.rewardBalanceOf(ACCOUNT));

    state.rollbackTo(new LedgerPoint(5L, filled(32, 0x02)));
    assertEquals(
        BALANCE,
        state.rewardBalanceOf(ACCOUNT),
        "the clamped delta is what was applied, so it is what must be undone");
  }

  @Test
  void aReorgRestoresTheBalanceExactlyUnderW35() {
    LedgerState state = seeded(LeiosPrototype.NONE);
    state.enableJournal(10);
    state.beginBlock(new LedgerPoint(10L, filled(32, 0x01)));
    state.applyTransaction(withdrawing(DECLARED));
    state.commitBlock();
    assertEquals(0L, state.rewardBalanceOf(ACCOUNT));

    state.rollbackTo(new LedgerPoint(5L, filled(32, 0x02)));
    assertEquals(BALANCE, state.rewardBalanceOf(ACCOUNT));
  }

  // ---- fixtures -------------------------------------------------------------

  private static LedgerState seeded(LeiosPrototype prototype) {
    LedgerState state = new LedgerState();
    state.setWithdrawalPrototype(prototype);
    state.seedRewards(Map.of(ACCOUNT, BALANCE));
    return state;
  }

  /**
   * A transaction whose only account effect is a withdrawal of {@code coin} from {@link #ACCOUNT}.
   */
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

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
