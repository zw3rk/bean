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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Finding 2, test 14 — the MEMPOOL and FORGE arm of the {@code prototype-2026w36} withdrawal rule.
 *
 * <p>The mempool never holds a decoded Dijkstra body (it admits a standalone transaction and
 * decodes it Conway-shaped), so it is one of the composition roots that reads the ARMED generation
 * rather than threading a per-transaction one. Missing this call site is a pure liveness defect in
 * the "too strict" direction: bean would refuse, and refuse to relay, wallet withdrawals the
 * network accepts.
 *
 * <p>The re-check arm is the subtler half. A held transaction is re-judged against the pass overlay
 * by {@code incrementalDropReason} and again by {@code ForgeRetention} before signing, and NEITHER
 * has a UTxO view to resolve reference scripts against — so neither can recompute {@code
 * plutusLegacyMode}. Recomputing there would be the consensus-unsafe direction (a legacy
 * transaction silently dropping onto the permissive branch), so the mode is pinned at admission and
 * carried on {@link Mempool.Tx}. These tests pin that the carried value is (a) actually set by the
 * admission funnels and (b) actually used by both re-check sites.
 */
final class Regression_w36_mempool_admits_partial_withdrawal {

  private static final long FUNDED = 100_000_000L;
  private static final long FEE = 200_000L;
  private static final long INPUT_COIN = 2_000_000L;
  private static final int ACCOUNT = 0xAA;

  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
  }

  // ---- admission ------------------------------------------------------------

  @Test
  void aW36MempoolAdmitsAPartialWithdrawal() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    LedgerState ls = stateWith(ACCOUNT, FUNDED);
    Mempool mempool = armedMempool(ls, input(0x01));

    assertTrue(
        mempool.add(withdrawTx(0x11, input(0x01), rewardAccount(ACCOUNT), FUNDED - 40_000L)),
        "w36 judges a script-free withdrawal by declared <= balance, so the mempool must admit"
            + " (and relay) it — refusing costs wallets their withdrawals and bean its votes");
    assertEquals(1, mempool.size());
  }

  @Test
  void aW35MempoolStillRefusesThatSameTransaction() {
    LeiosPrototype.arm(LeiosPrototype.NONE);
    LedgerState ls = stateWith(ACCOUNT, FUNDED);
    Mempool mempool = armedMempool(ls, input(0x01));

    assertFalse(
        mempool.add(withdrawTx(0x11, input(0x01), rewardAccount(ACCOUNT), FUNDED - 40_000L)),
        "the deployed generation keeps exact drain");
    assertEquals(0, mempool.size());
  }

  @Test
  void aW36MempoolStillRefusesAnOverdraw() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    LedgerState ls = stateWith(ACCOUNT, FUNDED);
    Mempool mempool = armedMempool(ls, input(0x01));

    assertFalse(
        mempool.add(withdrawTx(0x11, input(0x01), rewardAccount(ACCOUNT), FUNDED + 1)),
        "declared > balance is still refused");
  }

  // ---- the admitted transaction carries its mode ----------------------------

  @Test
  void theHeldTransactionCarriesTheModeItWasAdmittedUnder() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    LedgerState ls = stateWith(ACCOUNT, FUNDED);
    Mempool mempool = armedMempool(ls, input(0x01));
    assertTrue(
        mempool.add(withdrawTx(0x11, input(0x01), rewardAccount(ACCOUNT), FUNDED - 40_000L)));

    assertEquals(
        LedgerValidator.WithdrawalRule.UP_TO_BALANCE,
        mempool.snapshot().get(0).withdrawalRule(),
        "the re-check sites have no UTxO view to recompute the mode from, so the held record must"
            + " carry it");
  }

  // ---- the forge pre-signing re-check uses it -------------------------------

  @Test
  void theForgeRetainsAPackedPartialWithdrawal() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    LedgerState ls = stateWith(ACCOUNT, FUNDED);
    Mempool mempool = armedMempool(ls, input(0x01));
    assertTrue(
        mempool.add(withdrawTx(0x11, input(0x01), rewardAccount(ACCOUNT), FUNDED - 40_000L)));

    List<Mempool.Tx> held = mempool.snapshot();
    assertEquals(
        1,
        Mempool.retainForgeable(held, held, ls).size(),
        "dropping it here would build a block WITHOUT the transaction bean just admitted and"
            + " relayed — the packed subset must apply the mode it was admitted under");
  }

  @Test
  void theForgeStillDropsAPackedTransactionTheAccountCanNoLongerCover() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    LedgerState ls = stateWith(ACCOUNT, FUNDED);
    Mempool mempool = armedMempool(ls, input(0x01), input(0x02));
    // 60% then 50% of the same account: the first is fine, the second is not once sequenced.
    assertTrue(mempool.add(withdrawTx(0x11, input(0x01), rewardAccount(ACCOUNT), 60_000_000L)));
    List<Mempool.Tx> held = new java.util.ArrayList<>(mempool.snapshot());
    held.add(withdrawTx(0x12, input(0x02), rewardAccount(ACCOUNT), 50_000_000L));

    assertEquals(
        1,
        Mempool.retainForgeable(held, held, ls).size(),
        "60M + 50M exceeds the 100M the account holds — the pre-signing pass must sequence the"
            + " remainder and drop the second, or the forged block is invalid");
  }

  // ---- the held-set re-check uses it ----------------------------------------

  @Test
  void aHeldPartialWithdrawalDropsWhenTheChainShrinksTheAccountBelowIt() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    LedgerState ls = stateWith(ACCOUNT, FUNDED);
    Mempool mempool = armedMempool(ls, input(0x01));
    mempool.setCurrentSlot(10L);
    assertTrue(mempool.add(withdrawTx(0x11, input(0x01), rewardAccount(ACCOUNT), 60_000_000L)));

    // A followed block drains 50M of the account, leaving 50M — less than the held 60M.
    ls.applyTransaction(chainWithdrawal(50_000_000L));
    assertEquals(50_000_000L, ls.rewardBalanceOf(key(ACCOUNT)));

    mempool.setCurrentSlot(11L);
    mempool.revalidate();

    assertEquals(
        0,
        mempool.size(),
        "the amount test is a function of LIVE state in both modes — a held 60M withdrawal against"
            + " an account now holding 50M must drop, or it is packed into an invalid block");
  }

  @Test
  void aHeldPartialWithdrawalSurvivesWhenTheAccountStillCoversIt() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    LedgerState ls = stateWith(ACCOUNT, FUNDED);
    Mempool mempool = armedMempool(ls, input(0x01));
    mempool.setCurrentSlot(10L);
    assertTrue(mempool.add(withdrawTx(0x11, input(0x01), rewardAccount(ACCOUNT), 60_000_000L)));

    ls.applyTransaction(chainWithdrawal(10_000_000L)); // leaves 90M, still >= 60M

    mempool.setCurrentSlot(11L);
    mempool.revalidate();

    assertEquals(
        1,
        mempool.size(),
        "re-checking must not evict a held transaction the account can still cover — the whole"
            + " point of the relaxation is that it need not be an exact drain");
  }

  // ---- fixtures --------------------------------------------------------------

  private static Credential key(int b) {
    // A test-ring key (HC29): what it authorises carries a real witness.
    return Credential.keyHash(MempoolTxs.keyHash(b));
  }

  private static byte[] rewardAccount(int b) {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0;
    System.arraycopy(MempoolTxs.keyHash(b), 0, a, 1, 28);
    return a;
  }

  private static byte[] txId(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction.Input input(int b) {
    return new Transaction.Input(txId(b), 0);
  }

  private static Mempool.Tx withdrawTx(
      int id, Transaction.Input input, byte[] account, long declared) {
    byte[] outAddr = new byte[29];
    outAddr[0] = 0x60;
    Transaction t =
        new Transaction(
            txId(id),
            List.of(input),
            List.of(
                new Transaction.Output(
                    outAddr, Transaction.Value.ada(INPUT_COIN + declared - FEE))),
            FEE,
            declared,
            0L,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.empty()),
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1, // current_treasury_value: none (0 would declare one, G3)
            List.of(),
            List.of(new Transaction.Withdrawal(account, declared)));
    return MempoolTxs.signedOf(t);
  }

  /** A chain transaction (no inputs/outputs modelled) whose only effect is the withdrawal. */
  private static Transaction chainWithdrawal(long declared) {
    return new Transaction(
        txId(0x7F),
        List.of(),
        List.of(),
        0L,
        declared,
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
        List.of(new Transaction.Withdrawal(rewardAccount(ACCOUNT), declared)));
  }

  private static Map<Transaction.Input, UtxoEntry> baseWith(Transaction.Input... inputs) {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    for (Transaction.Input in : inputs) {
      base.put(in, new UtxoEntry(INPUT_COIN, null, MultiAsset.EMPTY));
    }
    return base;
  }

  private static LedgerState stateWith(int accountByte, long balance) {
    LedgerState ls = new LedgerState();
    ls.seedDelegations(Map.of(key(accountByte), new byte[28])); // registers the credential
    ls.seedRewards(Map.of(key(accountByte), balance));
    return ls;
  }

  private static Mempool armedMempool(LedgerState ls, Transaction.Input... funded) {
    Mempool mempool = new Mempool(baseWith(funded), new ProtocolParams(0, 0), 0, 1 << 20);
    mempool.setRewardAccounts(ls);
    return mempool;
  }
}
