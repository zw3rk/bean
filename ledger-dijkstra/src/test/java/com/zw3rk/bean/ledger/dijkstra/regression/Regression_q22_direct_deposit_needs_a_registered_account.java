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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.Field;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Q22: a {@code prototype-2026w36} direct deposit (body key 25) pays into an account that is
 * registered once its level's certificates have applied.
 *
 * <p>The rule, the Leios testnet's cardano-ledger {@code d93c6546}: ENTITIES runs {@code
 * validateMissingAccountsInDirectDeposits directDeposits network accountsAfterCerts} on the top
 * transaction ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Entities.hs:306-308},
 * the rule at {@code :326-335}), and SUBENTITIES the same against {@code accountsAfterSubCerts} on
 * each sub-transaction, after that level's withdrawals and certificates ({@code
 * Rules/SubEntities.hs:274-275}). It fails with {@code DirectDepositAccountsMissing} unless every
 * deposit names a registered credential on the ledger's network ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/State/Account.hs:337-353}, {@code
 * directDepositsMissingAccounts}). The pin {@code a8202cd7f3} is the same ({@code Entities.hs:301},
 * {@code :319-327}; {@code SubEntities.hs:274}). The w35 ledger {@code f3104f00} has no such rule,
 * and the relays' {@code cardano-ledger-conway-1.22.1.0} has no direct-deposit rule; the owner
 * ruled on 2026-10-14 that the Dijkstra era follows {@code d93c6546}.
 *
 * <p>bean credited only a registered account and accepted a deposit into any other one.
 */
final class Regression_q22_direct_deposit_needs_a_registered_account {

  private static final long DEPOSIT = 700_000L;
  private static final long KEY_DEPOSIT = 2_000_000L;

  private static final byte[] OTHER_IN = HierarchyWire.filled(32, 0xC3);
  private static final long OTHER_COIN = 4_000_000L;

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

  /** Key 25: {@code {reward_account => coin}}. */
  private static Field directDeposit(long coin) {
    return new Field(
        25,
        new CborWriter()
            .writeMapHeader(1)
            .writeBytes(rewardAccount())
            .writeUInt(coin)
            .toByteArray());
  }

  /** Key 4: one {@code reg_cert} {@code [7, [0, key hash], coin]} for the account. */
  private static Field registration() {
    return new Field(
        4,
        HierarchyWire.set(
            new CborWriter()
                .writeArrayHeader(3)
                .writeUInt(7)
                .writeEncoded(HierarchyWire.keyHashCredential())
                .writeUInt(KEY_DEPOSIT)
                .toByteArray()));
  }

  // ---- transactions ---------------------------------------------------------------------------

  /** A single-level transaction that pays {@link #DEPOSIT} into the account. */
  private static byte[] deposit() {
    return signed(
        body(
            inputs(PARENT_IN),
            outputs(PARENT_COIN - FEE - DEPOSIT),
            fee(FEE),
            directDeposit(DEPOSIT)));
  }

  /** A single-level transaction that registers the account and pays a deposit into it. */
  private static byte[] registerAndDeposit() {
    return signed(
        body(
            inputs(PARENT_IN),
            outputs(PARENT_COIN - FEE - KEY_DEPOSIT - DEPOSIT),
            fee(FEE),
            registration(),
            directDeposit(DEPOSIT)));
  }

  /** A transaction that registers the account and nothing else. */
  private static byte[] registerOnly() {
    return signed(
        body(inputs(OTHER_IN), outputs(OTHER_COIN - FEE - KEY_DEPOSIT), fee(FEE), registration()));
  }

  /** A hierarchy whose sub-transaction pays the deposit. */
  private static byte[] subLevelDeposit() {
    byte[] sub = signed(body(inputs(SUB_IN), outputs(SUB_COIN - DEPOSIT), directDeposit(DEPOSIT)));
    return signed(
        body(inputs(PARENT_IN), outputs(PARENT_COIN - FEE), fee(FEE), subTransactions(sub)));
  }

  private static DijkstraTx.DecodedTransaction w36(byte[] tx) {
    return DijkstraTx.decodeTransaction(tx, LeiosPrototype.W36);
  }

  // ---- state ----------------------------------------------------------------------------------

  private static Map<Transaction.Input, UtxoEntry> utxo() {
    Map<Transaction.Input, UtxoEntry> utxo = HierarchyWire.utxo();
    utxo.put(
        new Transaction.Input(OTHER_IN, 0), new UtxoEntry(OTHER_COIN, account(), MultiAsset.EMPTY));
    return utxo;
  }

  /** The live accounts: the account is registered iff {@code registered}. */
  private static RewardAccountView accounts(boolean registered) {
    return new RewardAccountView() {
      @Override
      public Accounts lookup(Collection<Credential> credentials) {
        Set<Credential> queried = new LinkedHashSet<>(credentials);
        Map<Credential, Long> resolved = new HashMap<>();
        if (registered && queried.contains(account())) {
          resolved.put(account(), 1_000_000L);
        }
        return new Accounts(queried, resolved, 1L);
      }

      @Override
      public long accountsVersion() {
        return 1L;
      }
    };
  }

  private static DijkstraLedgerValidator validator(boolean registered) {
    DijkstraLedgerValidator validator = HierarchyWire.validator(utxo());
    validator.setRewardAccounts(accounts(registered));
    return validator;
  }

  /**
   * Validate {@code txs} in order as one Leios closure pass, as {@code LedgerHandleTxApplier}
   * drives it: one overlay over the levels of all of them when {@link
   * LedgerValidator#openAccountsPass} opens one, else the live view per transaction.
   */
  private static void pass(RewardAccountView view, DijkstraTx.DecodedTransaction... txs) {
    List<Transaction> projected = new ArrayList<>();
    for (DijkstraTx.DecodedTransaction tx : txs) {
      projected.addAll(DijkstraLedgerValidator.levelProjections(tx));
    }
    RewardAccountView.Overlay overlay = LedgerValidator.openAccountsPass(view, projected);
    if (overlay != null) {
      overlay.setWithdrawalPrototype(LeiosPrototype.W36);
    }
    for (DijkstraTx.DecodedTransaction tx : txs) {
      DijkstraLedgerValidator validator = HierarchyWire.validator(utxo());
      if (overlay != null) {
        validator.pinAccounts(overlay);
      } else {
        validator.setRewardAccounts(view);
      }
      validator.validate(tx);
    }
  }

  private static void assertMissingAccount(Runnable validation) {
    ValidationException refused = assertThrows(ValidationException.class, validation::run);
    assertTrue(refused.getMessage().contains("DirectDepositAccountsMissing"), refused.getMessage());
  }

  // ---- the defect -------------------------------------------------------------------------------

  /** (−) A deposit into an account that is not registered. */
  @Test
  void aDepositIntoAnUnregisteredAccountIsRefused() {
    assertMissingAccount(() -> validator(false).validate(w36(deposit())));
  }

  /** (−) The same deposit made by a sub-transaction. */
  @Test
  void aSubTransactionsDepositIntoAnUnregisteredAccountIsRefused() {
    assertMissingAccount(() -> validator(false).validate(w36(subLevelDeposit())));
  }

  /** (−) The same inside a closure pass, where the pass overlay answers. */
  @Test
  void aDepositIntoAnUnregisteredAccountIsRefusedInAPass() {
    assertMissingAccount(() -> pass(accounts(false), w36(deposit())));
  }

  // ---- the valid neighbours ---------------------------------------------------------------------

  /** (+) A deposit into a registered account, alone and from a sub-transaction. */
  @Test
  void aDepositIntoARegisteredAccountIsAccepted() {
    assertDoesNotThrow(() -> validator(true).validate(w36(deposit())));
    assertDoesNotThrow(() -> validator(true).validate(w36(subLevelDeposit())));
    assertDoesNotThrow(() -> pass(accounts(true), w36(deposit())));
  }

  /** (+) The account is judged after the level's certificates: registered by the same level. */
  @Test
  void anAccountTheSameTransactionRegistersMayReceiveADeposit() {
    assertDoesNotThrow(() -> validator(false).validate(w36(registerAndDeposit())));
  }

  /** (+) An account an earlier transaction of the pass registered may receive a deposit. */
  @Test
  void anAccountAnEarlierTransactionOfThePassRegisteredMayReceiveADeposit() {
    assertDoesNotThrow(() -> pass(accounts(false), w36(registerOnly()), w36(deposit())));
  }

  /**
   * (+) {@code prototype-2026w35} (ledger {@code f3104f00}) has no such rule. There the deposit is
   * no conservation term either, so the transaction pays only its outputs and fee.
   */
  @Test
  void theW35GenerationAsksForNoAccount() {
    byte[] w35 =
        signed(
            body(inputs(PARENT_IN), outputs(PARENT_COIN - FEE), fee(FEE), directDeposit(DEPOSIT)));
    assertDoesNotThrow(
        () -> validator(false).validate(DijkstraTx.decodeTransaction(w35, LeiosPrototype.NONE)));
  }

  /**
   * (+) With no account state wired the rule is not judged, as bean's other account-membership
   * rules ({@code DELEG}, {@code GOVCERT}) are not on an unarmed validator.
   */
  @Test
  void anUnarmedValidatorDoesNotJudgeTheAccount() {
    assertDoesNotThrow(() -> HierarchyWire.validator(utxo()).validate(w36(deposit())));
  }
}
