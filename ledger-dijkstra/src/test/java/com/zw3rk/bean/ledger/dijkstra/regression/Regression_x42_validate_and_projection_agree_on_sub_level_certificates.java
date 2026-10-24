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
import static org.junit.jupiter.api.Assertions.assertEquals;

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
 * X42: {@code validate} and the level projection ({@code conwayLevels}) agree on a hierarchy whose
 * sub-transaction carries certificates or governance, in both generations, and a refused hierarchy
 * leaves nothing in the pass overlay.
 *
 * <p>From {@code prototype-2026w36} on both accept and fold such a sub level (T15): cardano-ledger
 * {@code d93c6546} and the pin {@code a8202cd7f3}, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Ledger.hs:401-467}, carry its certificate
 * and governance state into the parent; {@code cardano-ledger-conway-1.22.1.0} the same ({@code
 * Rules/Ledger.hs:421-424}). Under {@code prototype-2026w35} (ledger {@code f3104f00}, which
 * discards that state on a valid parent, {@code Rules/Ledger.hs:390}, {@code :414}, {@code :455})
 * bean refuses it, and upstream folds a transaction's accounts only into the state its LEDGER
 * transition returns ({@code pure $ LedgerState utxoStateFinal certStateAfterCERTS}, {@code :455}
 * there; {@code :483} at {@code d93c6546}), so a refused transaction must leave the next one the
 * accounts as they were.
 *
 * <p>bean refused it in {@code conwayLevels} only. {@code LedgerHandleTxApplier} calls that after
 * {@code validate}, which had already accepted the hierarchy and folded its parent's withdrawal
 * into the pass overlay, so a later closure transaction was judged against the effects of one that
 * was never applied. The tests drive the closure the way the applier does: {@code validate}, then
 * {@code conwayLevels}; a refusal of either skips the transaction.
 */
final class Regression_x42_validate_and_projection_agree_on_sub_level_certificates {

  private static final long BALANCE = 1_000_000L;
  private static final long KEY_DEPOSIT = 2_000_000L;
  private static final long GOV_DEPOSIT = 100_000L;
  private static final byte[] OTHER_IN = HierarchyWire.filled(32, 0xC3);
  private static final long OTHER_COIN = 2_000_000L;

  private static byte[] rewardAccount() {
    byte[] account = new byte[29];
    account[0] = (byte) 0xE0;
    System.arraycopy(HierarchyWire.keyHash(), 0, account, 1, 28);
    return account;
  }

  private static Credential account() {
    return Credential.keyHash(HierarchyWire.keyHash());
  }

  /** Key 5: {@code {reward_account => coin}}. */
  private static Field withdrawal(long coin) {
    return new Field(
        5,
        new CborWriter()
            .writeMapHeader(1)
            .writeBytes(rewardAccount())
            .writeUInt(coin)
            .toByteArray());
  }

  /** Key 4: one {@code reg_cert} {@code [7, [0, key hash], coin]} of the signing key's account. */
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

  /** Key 20: one {@code info_action} proposal returning its deposit to the signing key. */
  private static Field proposal() {
    return new Field(
        20,
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeUInt(GOV_DEPOSIT)
            .writeBytes(rewardAccount())
            .writeArrayHeader(1)
            .writeUInt(6)
            .writeArrayHeader(2)
            .writeText("u")
            .writeBytes(HierarchyWire.filled(32, 0x07))
            .toByteArray());
  }

  /** A sub level carrying {@code extra}, paying out its input less {@code paid}. */
  private static byte[] sub(long paid, Field... extra) {
    Field[] fields = new Field[2 + extra.length];
    fields[0] = inputs(SUB_IN);
    fields[1] = outputs(SUB_COIN - paid);
    System.arraycopy(extra, 0, fields, 2, extra.length);
    return signed(body(fields));
  }

  /**
   * A hierarchy whose parent withdraws {@code withdrawn} and whose one sub level is {@code sub}.
   */
  private static byte[] hierarchy(long withdrawn, byte[] sub) {
    List<Field> fields = new ArrayList<>();
    fields.add(inputs(PARENT_IN));
    fields.add(outputs(PARENT_COIN - FEE + withdrawn));
    fields.add(fee(FEE));
    if (withdrawn > 0) {
      fields.add(withdrawal(withdrawn));
    }
    fields.add(subTransactions(sub));
    return signed(body(fields.toArray(Field[]::new)));
  }

  /** A later closure transaction that withdraws {@code coin}. */
  private static byte[] laterWithdrawal(long coin) {
    return signed(
        body(inputs(OTHER_IN), outputs(OTHER_COIN - FEE + coin), fee(FEE), withdrawal(coin)));
  }

  private static Map<Transaction.Input, UtxoEntry> utxo() {
    Map<Transaction.Input, UtxoEntry> utxo = HierarchyWire.utxo();
    utxo.put(
        new Transaction.Input(OTHER_IN, 0), new UtxoEntry(OTHER_COIN, account(), MultiAsset.EMPTY));
    return utxo;
  }

  /** The signing key's account is registered and holds {@link #BALANCE}. */
  private static RewardAccountView accounts() {
    return new RewardAccountView() {
      @Override
      public Accounts lookup(Collection<Credential> credentials) {
        Set<Credential> queried = new LinkedHashSet<>(credentials);
        Map<Credential, Long> resolved = new HashMap<>();
        if (queried.contains(account())) {
          resolved.put(account(), BALANCE);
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
   * One closure pass under {@code generation}, as {@code LedgerHandleTxApplier} runs it: per
   * transaction {@code validate} then {@code conwayLevels}, a refusal of either skipping it.
   * Returns which were applied.
   */
  private static List<Boolean> closure(LeiosPrototype generation, byte[]... txs) {
    List<DijkstraTx.DecodedTransaction> decoded = new ArrayList<>();
    List<Transaction> projected = new ArrayList<>();
    for (byte[] tx : txs) {
      DijkstraTx.DecodedTransaction d = DijkstraTx.decodeTransaction(tx, generation);
      decoded.add(d);
      projected.addAll(DijkstraLedgerValidator.levelProjections(d));
    }
    RewardAccountView.Overlay overlay = LedgerValidator.openAccountsPass(accounts(), projected);
    overlay.setWithdrawalPrototype(generation);
    List<Boolean> applied = new ArrayList<>();
    for (DijkstraTx.DecodedTransaction tx : decoded) {
      DijkstraLedgerValidator validator = HierarchyWire.validator(utxo());
      validator.pinAccounts(overlay);
      try {
        validator.validate(tx);
        DijkstraLedgerValidator.conwayLevels(tx);
        applied.add(true);
      } catch (ValidationException refused) {
        applied.add(false);
      }
    }
    return applied;
  }

  /** {@code validate}'s verdict and {@code conwayLevels}' on {@code tx}, unpinned. */
  private static List<Boolean> verdicts(LeiosPrototype generation, byte[] tx) {
    DijkstraTx.DecodedTransaction decoded = DijkstraTx.decodeTransaction(tx, generation);
    boolean validates;
    try {
      HierarchyWire.validator(utxo()).validate(decoded);
      validates = true;
    } catch (ValidationException refused) {
      validates = false;
    }
    boolean projects;
    try {
      DijkstraLedgerValidator.conwayLevels(decoded);
      projects = true;
    } catch (ValidationException refused) {
      projects = false;
    }
    return List.of(validates, projects);
  }

  // ---- the defect: a refused w35 hierarchy leaves its parent's drain in the pass
  // -----------------

  /**
   * (−) w35: the hierarchy, whose sub level tables a proposal, is refused, so the later transaction
   * still finds the balance and drains it.
   */
  @Test
  void aRefusedW35HierarchyLeavesNoDrainInThePass() {
    assertEquals(
        List.of(false, true),
        closure(
            LeiosPrototype.NONE,
            hierarchy(BALANCE, sub(GOV_DEPOSIT, proposal())),
            laterWithdrawal(BALANCE)));
  }

  /** (−) w35: {@code validate} refuses what {@code conwayLevels} refuses. */
  @Test
  void underW35ValidateRefusesWhatTheProjectionRefuses() {
    assertEquals(
        List.of(false, false),
        verdicts(LeiosPrototype.NONE, hierarchy(0, sub(KEY_DEPOSIT, registration()))));
    assertEquals(
        List.of(false, false),
        verdicts(LeiosPrototype.NONE, hierarchy(0, sub(GOV_DEPOSIT, proposal()))));
  }

  // ---- the valid neighbours ---------------------------------------------------------------------

  /** (+) w36: both accept a sub level's certificate and its proposal, and fold them (T15). */
  @Test
  void underW36ValidateAndTheProjectionBothAccept() {
    assertEquals(
        List.of(true, true),
        verdicts(LeiosPrototype.W42, hierarchy(0, sub(KEY_DEPOSIT, registration()))));
    assertEquals(
        List.of(true, true),
        verdicts(LeiosPrototype.W42, hierarchy(0, sub(GOV_DEPOSIT, proposal()))));
  }

  /**
   * (+) w36: the accepted hierarchy's withdrawal is in the pass, so the later transaction finds the
   * account drained and may take nothing more from it.
   */
  @Test
  void anAcceptedW36HierarchysWithdrawalIsInThePass() {
    assertEquals(
        List.of(true, false),
        closure(
            LeiosPrototype.W42,
            hierarchy(BALANCE, sub(GOV_DEPOSIT, proposal())),
            laterWithdrawal(1)));
  }

  /** (+) w35: a hierarchy whose sub level carries neither is accepted by both, as before. */
  @Test
  void aW35HierarchyWithAPlainSubLevelIsAcceptedByBoth() {
    assertEquals(List.of(true, true), verdicts(LeiosPrototype.NONE, hierarchy(0, sub(0))));
  }
}
