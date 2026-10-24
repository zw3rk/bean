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
package com.zw3rk.bean.ledger.dijkstra.regression;

import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.FEE;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.PARENT_COIN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.PARENT_IN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.SUB_COIN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.SUB_IN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.body;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.fee;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.inputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.outputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.signed;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subTransactions;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * E17: from {@code prototype-2026w36} on, a direct deposit (body key 25) is paid for by its level
 * and credited to its reward account after the level's certificates.
 *
 * <p>The rule, cardano-ledger {@code d93c6546} (the revision the Leios testnet runs), the same at
 * the pin {@code a8202cd7f3}:
 *
 * <ul>
 *   <li>{@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs:145}: {@code
 *       localProducedValue} of every body ends with {@code inject (fold (unDirectDeposits ...))},
 *       so the coin is produced value of its level;
 *   <li>{@code Rules/Entities.hs:306-310} (pin {@code :299-303}): after CERTS, {@code
 *       applyDirectDeposits} adds the coin to the account's balance; {@code
 *       Rules/SubEntities.hs:275-277} does the same for a sub-transaction after SUBCERTS; {@code
 *       libs/cardano-ledger-core/src/Cardano/Ledger/State/Account.hs:297-327} adjusts a registered
 *       account only.
 * </ul>
 *
 * The w35 ledger {@code f3104f00} has neither (only the network check), and {@code
 * cardano-ledger-conway-1.22.1.0} has no direct-deposit rule; the owner ruled on 2026-10-14 that
 * the Dijkstra era follows {@code d93c6546}.
 *
 * <p>bean never credited the coin, so a later withdrawal of it was judged against the old balance
 * and refused. It also left the coin out of value conservation, so a deposit that was paid for did
 * not balance, and one that was not paid for did.
 */
final class Regression_e17_direct_deposit_is_paid_and_credited {

  private static final long BALANCE = 1_000_000L;
  private static final long DEPOSIT = 700_000L;

  private static final byte[] OTHER_IN = HierarchyWire.filled(32, 0xC3);
  private static final long OTHER_COIN = 2_000_000L;

  /** {@code 0xE0 || key hash}: the testnet reward account of the key that signs every level. */
  private static byte[] rewardAccount() {
    byte[] account = new byte[29];
    account[0] = (byte) 0xE0;
    System.arraycopy(HierarchyWire.keyHash(), 0, account, 1, 28);
    return account;
  }

  private static Credential account() {
    return Credential.keyHash(HierarchyWire.keyHash());
  }

  /** Key 5 or key 25: {@code {reward_account => coin}}. */
  private static HierarchyWire.Field accountMap(int key, long coin) {
    return new HierarchyWire.Field(
        key,
        new CborWriter()
            .writeMapHeader(1)
            .writeBytes(rewardAccount())
            .writeUInt(coin)
            .toByteArray());
  }

  private static HierarchyWire.Field directDeposit(long coin) {
    return accountMap(25, coin);
  }

  private static HierarchyWire.Field withdrawal(long coin) {
    return accountMap(5, coin);
  }

  // ---- transactions ---------------------------------------------------------------------------

  /** A single-level transaction that pays {@link #DEPOSIT} into the account out of its input. */
  private static byte[] paidDeposit() {
    return signed(
        body(
            inputs(PARENT_IN),
            outputs(PARENT_COIN - FEE - DEPOSIT),
            fee(FEE),
            directDeposit(DEPOSIT)));
  }

  /** The same deposit with the coin not paid: inputs = outputs + fee. */
  private static byte[] unpaidDeposit() {
    return signed(
        body(inputs(PARENT_IN), outputs(PARENT_COIN - FEE), fee(FEE), directDeposit(DEPOSIT)));
  }

  /** A hierarchy whose sub-transaction pays {@link #DEPOSIT} into the account. */
  private static byte[] subLevelDeposit() {
    byte[] sub = signed(body(inputs(SUB_IN), outputs(SUB_COIN - DEPOSIT), directDeposit(DEPOSIT)));
    return signed(
        body(inputs(PARENT_IN), outputs(PARENT_COIN - FEE), fee(FEE), subTransactions(sub)));
  }

  /** A transaction that withdraws {@code coin} from the account and pays it out. */
  private static byte[] withdrawing(long coin) {
    return signed(
        body(inputs(OTHER_IN), outputs(OTHER_COIN + coin - FEE), fee(FEE), withdrawal(coin)));
  }

  private static DijkstraTx.DecodedTransaction w36(byte[] tx) {
    return DijkstraTx.decodeTransaction(tx, LeiosPrototype.W42);
  }

  // ---- state ----------------------------------------------------------------------------------

  private static Map<Transaction.Input, UtxoEntry> utxo() {
    Map<Transaction.Input, UtxoEntry> utxo = HierarchyWire.utxo();
    utxo.put(
        new Transaction.Input(OTHER_IN, 0), new UtxoEntry(OTHER_COIN, account(), MultiAsset.EMPTY));
    return utxo;
  }

  /** The account is registered and holds {@link #BALANCE}. */
  private static RewardAccountView accounts() {
    return new RewardAccountView() {
      @Override
      public Accounts lookup(Collection<Credential> credentials) {
        Set<Credential> queried = new LinkedHashSet<>();
        Map<Credential, Long> resolved = new HashMap<>();
        for (Credential c : credentials) {
          queried.add(c);
          if (c.equals(account())) {
            resolved.put(c, BALANCE);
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

  /**
   * Validate {@code txs} in order as one Leios closure pass: one validator per transaction, every
   * one pinned to the one overlay over all of them (LedgerHandleTxApplier's pass).
   */
  private static void pass(DijkstraTx.DecodedTransaction... txs) {
    List<Transaction> projected =
        java.util.Arrays.stream(txs).map(DijkstraLedgerValidator::conwayProjection).toList();
    RewardAccountView.Overlay overlay = LedgerValidator.openAccountsPass(accounts(), projected);
    overlay.setWithdrawalPrototype(LeiosPrototype.W42);
    Map<Transaction.Input, UtxoEntry> utxo = utxo();
    for (DijkstraTx.DecodedTransaction tx : txs) {
      DijkstraLedgerValidator validator = HierarchyWire.validator(utxo);
      validator.pinAccounts(overlay);
      validator.validate(tx);
    }
  }

  // ---- the defect: the deposit is paid for and credited --------------------------------------

  /** (+) A deposit its transaction pays for balances. */
  @Test
  void aPaidDepositConservesValue() {
    assertDoesNotThrow(() -> HierarchyWire.validator(utxo()).validate(w36(paidDeposit())));
  }

  /** (−) A deposit its transaction does not pay for does not balance. */
  @Test
  void anUnpaidDepositDoesNotConserveValue() {
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> HierarchyWire.validator(utxo()).validate(w36(unpaidDeposit())));
    assertTrue(refused.getMessage().contains("not conserved"), refused.getMessage());
  }

  /** (+) A later transaction of the pass may withdraw the balance plus the deposit. */
  @Test
  void theDepositedCoinCanBeWithdrawnLaterInThePass() {
    assertDoesNotThrow(() -> pass(w36(paidDeposit()), w36(withdrawing(BALANCE + DEPOSIT))));
  }

  /** (+) The same for a deposit made by a sub-transaction. */
  @Test
  void aSubTransactionsDepositCanBeWithdrawnLaterInThePass() {
    assertDoesNotThrow(() -> pass(w36(subLevelDeposit()), w36(withdrawing(BALANCE + DEPOSIT))));
  }

  /** (+) The stake fold pays a sub-transaction's deposit into the reward balance. */
  @Test
  void theFoldCreditsTheRewardBalance() {
    LedgerState state = new LedgerState();
    state.seedRegisteredStake(List.of(account()));
    state.seedRewards(Map.of(account(), BALANCE));
    for (TxLevelProjection.TxLevel level :
        DijkstraLedgerValidator.conwayLevels(w36(subLevelDeposit()))) {
      state.applyTransaction(level.tx());
    }
    assertEquals(BALANCE + DEPOSIT, state.rewardBalanceOf(account()));
  }

  // ---- the valid neighbours -------------------------------------------------------------------

  /** (−) One lovelace more than the balance plus the deposit is still refused. */
  @Test
  void withdrawingMoreThanTheCreditedBalanceIsRefused() {
    assertThrows(
        ValidationException.class,
        () -> pass(w36(paidDeposit()), w36(withdrawing(BALANCE + DEPOSIT + 1))));
  }

  /** (+) The fold credits no account that is not registered. */
  @Test
  void theFoldCreditsNoUnregisteredAccount() {
    LedgerState state = new LedgerState();
    for (TxLevelProjection.TxLevel level :
        DijkstraLedgerValidator.conwayLevels(w36(subLevelDeposit()))) {
      state.applyTransaction(level.tx());
    }
    assertEquals(0L, state.rewardBalanceOf(account()));
  }

  /**
   * (+) {@code prototype-2026w35} applies no direct deposit (ledger {@code f3104f00}): the unpaid
   * shape still balances there, and the w35 projection carries nothing to credit.
   */
  @Test
  void theW35GenerationNeitherChargesNorCredits() {
    DijkstraTx.DecodedTransaction w35 =
        DijkstraTx.decodeTransaction(unpaidDeposit(), LeiosPrototype.NONE);
    assertDoesNotThrow(() -> HierarchyWire.validator(utxo()).validate(w35));
    LedgerState state = new LedgerState();
    state.seedRegisteredStake(List.of(account()));
    state.seedRewards(Map.of(account(), BALANCE));
    for (TxLevelProjection.TxLevel level : DijkstraLedgerValidator.conwayLevels(w35)) {
      state.applyTransaction(level.tx());
    }
    assertEquals(BALANCE, state.rewardBalanceOf(account()));
  }
}
