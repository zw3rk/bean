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

import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.PARENT_COIN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.PARENT_IN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.SUB_COIN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.SUB_IN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.filled;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.input;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.parentBody;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.set;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.signed;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subBody;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subTransactions;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.transaction;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.witnessSet;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.Field;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * N18: a parent that carries redeemers pledges collateral, with sub-transactions as without.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: the top-level UTXO rule runs {@code
 * validateBatchCollateral pp tx originalUtxo} ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:398}), which runs {@code
 * Babbage.validateTotalCollateral} over the top transaction's collateral when the top transaction
 * or one of its sub-transactions has redeemers ({@code :297-315}). {@code validateTotalCollateral}
 * ({@code eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:231-253}) wants at least one
 * collateral input in the UTxO, every one of them key-locked, an ADA-only balance, the declared
 * total when one is declared, and {@code balance * 100 >= fee * collateralPercentage}.
 *
 * <p>The relays' {@code cardano-ledger-conway-1.22.1.0} runs Babbage's UTXO checks on the top
 * transaction ({@code Dijkstra/Rules/Utxo.hs:282}, {@code babbageUtxoValidation}), whose {@code
 * feesOK} runs the same {@code validateTotalCollateral} when the top transaction itself has
 * redeemers ({@code Babbage/Rules/Utxo.hs:217-219}, {@code :239-261}). The two agree whenever the
 * parent has redeemers. They differ when only a sub-transaction has them: the pin asks for
 * collateral, the relays' revision does not. bean follows the pin there, and {@link
 * #aRedeemerOnASubTransactionAloneAsksTheParentForCollateral} holds that.
 *
 * <p>bean ran this rule family for a transaction with no sub-transactions and, for a hierarchy,
 * only the cap on the number of collateral inputs.
 *
 * <p>The parent spends an output locked by a Plutus V3 script, supplies the script and one spending
 * redeemer, and pays a fee of {@link HierarchyWire#FEE}; with {@code collateralPercentage} 150 it
 * owes 300 000 of collateral.
 */
final class Regression_n18_hierarchy_parent_redeemers_need_collateral {

  private static final byte[] COLLATERAL_IN = filled(32, 0xC0);
  private static final long ENOUGH = 300_000L;

  /** A well-formed Plutus V3 script (UTXOW script well-formedness deserialises it; NDC-2). */
  private static final WitnessSet.PlutusScript SCRIPT = wellFormedV3(0x33);

  /**
   * NDC-2: a WELL-FORMED PlutusV3 script, distinct per {@code marker}. UTXOW's script
   * well-formedness ({@code validateScriptsWellFormed}, Babbage {@code Rules/Utxow.hs:249-290})
   * deserialises every witness script, so a placeholder byte string is no longer a script.
   */
  private static WitnessSet.PlutusScript wellFormedV3(int marker) {
    UplcAst.Program program =
        new UplcAst.Program(
            new UplcAst.Version(1, 0, 0),
            new UplcAst.Term.Constant(
                new UplcAst.Const.IntegerValue(java.math.BigInteger.valueOf(marker))));
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3,
        new CborWriter().writeBytes(UplcFlatEncoder.encode(program)).toByteArray());
  }

  /** {@code collateralPercentage} 150; no fee, size, deposit or execution-unit rule engaged. */
  private static final ProtocolParams PP =
      new ProtocolParams(
          0,
          0,
          0,
          0,
          0,
          0,
          Ratio.ZERO,
          150,
          0,
          0,
          0,
          0,
          0,
          CostModels.EMPTY,
          Ratio.ZERO,
          Ratio.ZERO);

  private static final Credential KEY = Credential.keyHash(HierarchyWire.keyHash());
  private static final Credential SCRIPT_LOCK = Credential.scriptHash(SCRIPT.scriptHash());

  /** Key 13: the one collateral input. */
  private static Field collateral() {
    return new Field(13, set(input(COLLATERAL_IN)));
  }

  /** Witness-set key 5: {@code {[0 (spend), 0] => [0, [1, 1]]}}. */
  private static Field spendRedeemer() {
    return new Field(
        5,
        new CborWriter()
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeUInt(1)
            .toByteArray());
  }

  /** Witness-set key 7: the Plutus V3 script. */
  private static Field script() {
    return new Field(7, set(new CborWriter().writeBytes(SCRIPT.cbor()).toByteArray()));
  }

  /** A level that spends a script-locked output: its own signature, the redeemer, the script. */
  private static byte[] scriptSpending(byte[] rawBody) {
    return transaction(rawBody, witnessSet(rawBody, spendRedeemer(), script()), null);
  }

  /** The hierarchy whose parent spends the script-locked output and carries {@code extra}. */
  private static byte[] parentWithRedeemer(Field... extra) {
    Field[] fields = new Field[extra.length + 1];
    System.arraycopy(extra, 0, fields, 0, extra.length);
    fields[extra.length] = subTransactions(signed(subBody()));
    return scriptSpending(parentBody(fields));
  }

  /**
   * A validator over the parent's input locked by {@code parentLock}, the sub-transaction's locked
   * by {@code subLock}, and {@code collateralEntry} at the collateral input when it is not null.
   */
  private static DijkstraLedgerValidator validator(
      Credential parentLock, Credential subLock, UtxoEntry collateralEntry) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(PARENT_IN, 0),
        new UtxoEntry(PARENT_COIN, parentLock, MultiAsset.EMPTY));
    utxo.put(new Transaction.Input(SUB_IN, 0), new UtxoEntry(SUB_COIN, subLock, MultiAsset.EMPTY));
    if (collateralEntry != null) {
      utxo.put(new Transaction.Input(COLLATERAL_IN, 0), collateralEntry);
    }
    return new DijkstraLedgerValidator(input -> Optional.ofNullable(utxo.get(input)), PP);
  }

  private static <T> void assertRefusedAs(
      Class<T> failure, UtxoEntry collateralEntry, Field... parentExtra) {
    byte[] tx = parentWithRedeemer(parentExtra);
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                validator(SCRIPT_LOCK, KEY, collateralEntry)
                    .validate(DijkstraTx.decodeTransaction(tx)));
    assertInstanceOf(failure, refused.structuredError().orElse(null), refused.getMessage());
  }

  // ---- the defect -------------------------------------------------------------------------------

  /** (−) No collateral input at all. */
  @Test
  void aParentWithRedeemersAndNoCollateralIsRefused() {
    assertRefusedAs(ConwayApplyTxErr.NoCollateralInputs.class, null);
  }

  /** (−) A collateral input locked by a script. */
  @Test
  void aParentWithRedeemersAndScriptLockedCollateralIsRefused() {
    assertRefusedAs(
        ConwayApplyTxErr.ScriptsNotPaidUtxo.class,
        new UtxoEntry(ENOUGH, Credential.scriptHash(filled(28, 0x5C)), MultiAsset.EMPTY),
        collateral());
  }

  /** (−) Collateral one lovelace short of {@code fee * 150 / 100}. */
  @Test
  void aParentWithRedeemersAndTooLittleCollateralIsRefused() {
    assertRefusedAs(
        ConwayApplyTxErr.InsufficientCollateral.class,
        new UtxoEntry(ENOUGH - 1, KEY, MultiAsset.EMPTY),
        collateral());
  }

  // ---- the valid neighbours ---------------------------------------------------------------------

  /** (+) Key-locked collateral of exactly {@code fee * 150 / 100}. */
  @Test
  void aParentWithRedeemersAndEnoughKeyLockedCollateralIsAccepted() {
    byte[] tx = parentWithRedeemer(collateral());
    assertDoesNotThrow(
        () ->
            validator(SCRIPT_LOCK, KEY, new UtxoEntry(ENOUGH, KEY, MultiAsset.EMPTY))
                .validate(DijkstraTx.decodeTransaction(tx)));
  }

  /** (+) No redeemers anywhere: no collateral is asked for. */
  @Test
  void aHierarchyWithoutRedeemersNeedsNoCollateral() {
    byte[] tx = signed(parentBody(subTransactions(signed(subBody()))));
    assertDoesNotThrow(() -> validator(KEY, KEY, null).validate(DijkstraTx.decodeTransaction(tx)));
  }

  /**
   * (−) Only the sub-transaction has a redeemer and the parent pledges no collateral. The pin
   * refuses this ({@code Dijkstra/Rules/Utxo.hs:312-314}); the relays' revision accepts it, since
   * its SUBUTXO checks nothing ({@code Dijkstra/Rules/SubUtxo.hs:168-170}) and {@code feesOK} reads
   * the top transaction's redeemers alone. bean follows the pin.
   */
  @Test
  void aRedeemerOnASubTransactionAloneAsksTheParentForCollateral() {
    byte[] sub = scriptSpending(subBody());
    byte[] tx = signed(parentBody(subTransactions(sub)));
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validator(KEY, SCRIPT_LOCK, null).validate(DijkstraTx.decodeTransaction(tx)));
    assertInstanceOf(
        ConwayApplyTxErr.NoCollateralInputs.class,
        refused.structuredError().orElse(null),
        refused.getMessage());
  }

  /** (+) The same hierarchy with enough key-locked collateral on the parent. */
  @Test
  void aRedeemerOnASubTransactionAloneIsAcceptedWithCollateralOnTheParent() {
    byte[] sub = scriptSpending(subBody());
    byte[] tx = signed(parentBody(collateral(), subTransactions(sub)));
    assertDoesNotThrow(
        () ->
            validator(KEY, SCRIPT_LOCK, new UtxoEntry(ENOUGH, KEY, MultiAsset.EMPTY))
                .validate(DijkstraTx.decodeTransaction(tx)));
  }
}
