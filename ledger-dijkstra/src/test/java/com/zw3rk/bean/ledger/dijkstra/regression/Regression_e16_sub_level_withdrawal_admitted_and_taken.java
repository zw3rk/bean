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
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.input;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.inputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.outputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.set;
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
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * E16: from {@code prototype-2026w36} on, a sub-transaction may withdraw, and its withdrawal is
 * taken from the account before the next level runs.
 *
 * <p>The rule, cardano-ledger {@code d93c6546} (the revision the Leios testnet runs):
 *
 * <ul>
 *   <li>{@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubEntities.hs:261-264}: a sub
 *       level's account must be registered before the transaction and now; {@code applyWithdrawals}
 *       then takes the amount from it;
 *   <li>{@code Rules/Entities.hs:286-301}, {@code :341-406}: outside Plutus legacy mode the
 *       withdrawals of every level together are at most each account's balance before the
 *       transaction; in legacy mode those of the sub levels are, and each top-level withdrawal
 *       drains its account as the sub levels leave it.
 * </ul>
 *
 * The w35 ledger {@code f3104f00} admits a sub-level withdrawal when delegated to a DRep and never
 * takes it ({@code Rules/SubLedger.hs:257}); the pin {@code a8202cd7f3} bounds the batch in UTXO
 * ({@code Rules/Utxo.hs:265-289}); {@code cardano-ledger-conway-1.22.1.0} admits it when delegated
 * and never takes it. The owner ruled on 2026-10-14 that the Dijkstra era follows {@code d93c6546}.
 *
 * <p>bean refused every hierarchy whose sub-transaction withdraws, so it left the Leios chain at
 * the first such transaction the network applied.
 */
final class Regression_e16_sub_level_withdrawal_admitted_and_taken {

  private static final long BALANCE = 1_000_000L;

  private static final byte[] OTHER_IN = HierarchyWire.filled(32, 0xC3);
  private static final long OTHER_COIN = 2_000_000L;
  private static final byte[] SCRIPT_IN = HierarchyWire.filled(32, 0xC4);
  private static final long SCRIPT_COIN = 4_000_000L;
  private static final byte[] REFERENCE_IN = HierarchyWire.filled(32, 0xC5);

  /** Only its hash and language matter: nothing here runs it. */
  private static final WitnessSet.PlutusScript V3 =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V3, HierarchyWire.filled(16, 0x7C));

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

  private static HierarchyWire.Field withdrawal(long coin) {
    return new HierarchyWire.Field(
        5,
        new CborWriter()
            .writeMapHeader(1)
            .writeBytes(rewardAccount())
            .writeUInt(coin)
            .toByteArray());
  }

  // ---- transactions ---------------------------------------------------------------------------

  /** A sub-transaction that withdraws {@code coin} and pays it out with its input. */
  private static byte[] subWithdrawing(long coin) {
    return signed(body(inputs(SUB_IN), outputs(SUB_COIN + coin), withdrawal(coin)));
  }

  /**
   * A hierarchy: the parent withdraws {@code parentCoin} (none when 0), its one sub-transaction
   * withdraws {@code subCoin}; each level pays out what it withdraws.
   */
  private static byte[] hierarchy(long parentCoin, long subCoin) {
    List<HierarchyWire.Field> fields = new ArrayList<>();
    fields.add(inputs(PARENT_IN));
    fields.add(outputs(PARENT_COIN - FEE + parentCoin));
    fields.add(fee(FEE));
    if (parentCoin > 0) {
      fields.add(withdrawal(parentCoin));
    }
    fields.add(subTransactions(subWithdrawing(subCoin)));
    return signed(body(fields.toArray(HierarchyWire.Field[]::new)));
  }

  /**
   * The same shape with a parent in Plutus legacy mode: it also spends an output locked by {@link
   * #V3}, which it reads from a reference input.
   */
  private static byte[] legacyHierarchy(long parentCoin, long subCoin) {
    return signed(
        body(
            new HierarchyWire.Field(0, set(input(PARENT_IN), input(SCRIPT_IN))),
            outputs(PARENT_COIN + SCRIPT_COIN - FEE + parentCoin),
            fee(FEE),
            withdrawal(parentCoin),
            new HierarchyWire.Field(18, set(input(REFERENCE_IN))),
            subTransactions(subWithdrawing(subCoin))));
  }

  /** A single-level transaction that withdraws {@code coin} and pays it out. */
  private static byte[] withdrawing(long coin) {
    return signed(
        body(inputs(OTHER_IN), outputs(OTHER_COIN + coin - FEE), fee(FEE), withdrawal(coin)));
  }

  private static DijkstraTx.DecodedTransaction w36(byte[] tx) {
    return DijkstraTx.decodeTransaction(tx, LeiosPrototype.W36);
  }

  // ---- state ----------------------------------------------------------------------------------

  private static Map<Transaction.Input, UtxoEntry> utxo() {
    Map<Transaction.Input, UtxoEntry> utxo = HierarchyWire.utxo();
    utxo.put(
        new Transaction.Input(OTHER_IN, 0), new UtxoEntry(OTHER_COIN, account(), MultiAsset.EMPTY));
    utxo.put(
        new Transaction.Input(SCRIPT_IN, 0),
        new UtxoEntry(SCRIPT_COIN, Credential.scriptHash(V3.scriptHash()), MultiAsset.EMPTY));
    utxo.put(
        new Transaction.Input(REFERENCE_IN, 0),
        new UtxoEntry(1_000_000L, account(), MultiAsset.EMPTY, V3));
    return utxo;
  }

  /** The account holds {@link #BALANCE} when {@code registered}; nothing else is registered. */
  private static RewardAccountView accounts(boolean registered) {
    return new RewardAccountView() {
      @Override
      public Accounts lookup(Collection<Credential> credentials) {
        Set<Credential> queried = new LinkedHashSet<>();
        Map<Credential, Long> resolved = new HashMap<>();
        for (Credential c : credentials) {
          queried.add(c);
          if (registered && c.equals(account())) {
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

  private static void validate(byte[] tx, boolean registered) {
    DijkstraLedgerValidator validator = HierarchyWire.validator(utxo());
    validator.setRewardAccounts(accounts(registered));
    validator.validate(w36(tx));
  }

  /**
   * {@code txs} in order as one closure pass, as LedgerHandleTxApplier drives it. The union is over
   * the top transactions here; the last one withdraws from the one account, so it is covered.
   */
  private static void pass(byte[]... txs) {
    List<Transaction> projected = new ArrayList<>();
    for (byte[] tx : txs) {
      projected.add(DijkstraLedgerValidator.conwayProjection(w36(tx)));
    }
    RewardAccountView.Overlay overlay = LedgerValidator.openAccountsPass(accounts(true), projected);
    overlay.setWithdrawalPrototype(LeiosPrototype.W36);
    for (byte[] tx : txs) {
      DijkstraLedgerValidator validator = HierarchyWire.validator(utxo());
      validator.pinAccounts(overlay);
      validator.validate(w36(tx));
    }
  }

  // ---- the defect: a sub-level withdrawal is admitted -----------------------------------------

  /** (+) RUL-79: 600 000 by the parent and 400 000 by the sub-transaction from 1 000 000. */
  @Test
  void parentAndSubWithdrawalsWithinTheBalanceAreAccepted() {
    assertDoesNotThrow(() -> validate(hierarchy(600_000L, 400_000L), true));
  }

  /** (+) Only the sub-transaction withdraws. */
  @Test
  void aSubOnlyWithdrawalIsAccepted() {
    assertDoesNotThrow(() -> validate(hierarchy(0L, 400_000L), true));
  }

  /** (+) Legacy mode: the parent drains what the sub-transaction leaves. */
  @Test
  void aLegacyParentDrainsWhatTheSubTransactionLeaves() {
    assertDoesNotThrow(() -> validate(legacyHierarchy(BALANCE - 400_000L, 400_000L), true));
  }

  /** (+) The next transaction of a pass sees the account as the sub-transaction left it. */
  @Test
  void theSubLevelWithdrawalIsTakenFromTheAccountInThePass() {
    assertDoesNotThrow(() -> pass(hierarchy(0L, 400_000L), withdrawing(BALANCE - 400_000L)));
  }

  /** (+) The stake fold takes a sub level's withdrawal from the reward balance. */
  @Test
  void theFoldTakesTheSubLevelWithdrawal() {
    LedgerState state = new LedgerState();
    state.setLeiosPrototype(LeiosPrototype.W36);
    state.seedRegisteredStake(List.of(account()));
    state.seedRewards(Map.of(account(), BALANCE));
    for (TxLevelProjection.TxLevel level :
        DijkstraLedgerValidator.conwayLevels(w36(hierarchy(0L, 400_000L)))) {
      state.applyTransaction(level.tx());
    }
    assertEquals(BALANCE - 400_000L, state.rewardBalanceOf(account()));
  }

  // ---- the valid neighbours: what is still refused --------------------------------------------

  /** (−) 600 000 and 400 001 exceed 1 000 000. */
  @Test
  void aBatchAboveTheBalanceIsRefused() {
    assertThrows(ValidationException.class, () -> validate(hierarchy(600_000L, 400_001L), true));
  }

  /** (−) A sub-transaction alone may not withdraw more than the balance either. */
  @Test
  void aSubLevelWithdrawalAboveTheBalanceIsRefused() {
    assertThrows(ValidationException.class, () -> validate(hierarchy(0L, BALANCE + 1), true));
  }

  /** (−) A sub-transaction withdrawing from an account that is not registered. */
  @Test
  void aSubLevelWithdrawalFromAnUnregisteredAccountIsRefused() {
    ValidationException refused =
        assertThrows(ValidationException.class, () -> validate(hierarchy(0L, 400_000L), false));
    assertTrue(refused.getMessage().contains("unregistered"), refused.getMessage());
  }

  /** (−) Legacy mode: a parent draining the balance before the sub-transaction took its share. */
  @Test
  void aLegacyParentDrainingTheOriginalBalanceIsRefused() {
    assertThrows(
        ValidationException.class, () -> validate(legacyHierarchy(BALANCE, 400_000L), true));
  }

  /** (−) In the pass, the next transaction may not withdraw what the sub-transaction took. */
  @Test
  void theNextTransactionMayNotWithdrawWhatTheSubLevelTook() {
    assertThrows(
        ValidationException.class,
        () -> pass(hierarchy(0L, 400_000L), withdrawing(BALANCE - 400_000L + 1)));
  }

  /**
   * (−) {@code prototype-2026w35} still refuses a sub-level withdrawal (ledger {@code f3104f00}).
   */
  @Test
  void theW35GenerationStillRefusesASubLevelWithdrawal() {
    DijkstraLedgerValidator validator = HierarchyWire.validator(utxo());
    validator.setRewardAccounts(accounts(true));
    assertThrows(
        ValidationException.class,
        () ->
            validator.validate(
                DijkstraTx.decodeTransaction(hierarchy(0L, 400_000L), LeiosPrototype.NONE)));
  }
}
