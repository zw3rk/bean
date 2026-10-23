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
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.body;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.fee;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.filled;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.input;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.inputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.outputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.set;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.signed;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subBody;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subTransactions;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.utxo;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.validator;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.Field;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * PLT3-6: the Dijkstra validator resolves the top transaction's collateral inputs even when no
 * level carries redeemers.
 *
 * <p>The rule, cardano-ledger {@code dijkstraUtxoTransition} ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:354-360}): {@code
 * validateBadInputsUTxO} scans {@code allInputs = spendInputs ∪ collInputs ∪ refInputs}
 * unconditionally. bean's {@code requireCollateralRules} — the only rule that resolved collateral —
 * is gated on non-empty redeemers, so a redeemer-less transaction (single-level on the {@code
 * !phase2Valid} arm, or a hierarchy with no redeemers at any level) naming a nonexistent {@code
 * collateral_inputs} entry was accepted where {@code cardano-node} fails with {@code
 * BadInputsUTxO}.
 */
final class Regression_PLT3_6_redeemerless_collateral_resolves {

  private static final byte[] MISSING = filled(32, 0xC0);
  private static final byte[] GOOD = filled(32, 0xC1);
  private static final long GOOD_COIN = 1_000_000L;

  /** Key 13: the one collateral input. */
  private static Field collateral(byte[] txId) {
    return new Field(13, set(input(txId)));
  }

  /** The hierarchy UTxO plus a funded, key-locked collateral input. */
  private static Map<Transaction.Input, UtxoEntry> utxoWithCollateral() {
    Map<Transaction.Input, UtxoEntry> utxo = utxo();
    utxo.put(
        new Transaction.Input(GOOD, 0),
        new UtxoEntry(GOOD_COIN, Credential.keyHash(HierarchyWire.keyHash()), MultiAsset.EMPTY));
    return utxo;
  }

  private static DijkstraLedgerValidator validatorWithCollateral() {
    Map<Transaction.Input, UtxoEntry> utxo = utxoWithCollateral();
    return new DijkstraLedgerValidator(input -> Optional.ofNullable(utxo.get(input)));
  }

  /** A single-level transaction carrying {@code collateralTxId} as its collateral, no redeemers. */
  private static byte[] singleLevel(byte[] collateralTxId) {
    return signed(
        body(inputs(PARENT_IN), outputs(PARENT_COIN - FEE), fee(FEE), collateral(collateralTxId)));
  }

  /** A parent-plus-sub hierarchy whose parent carries {@code collateralTxId}, no redeemers. */
  private static byte[] hierarchy(byte[] collateralTxId) {
    byte[] sub = signed(subBody());
    return signed(
        body(
            inputs(PARENT_IN),
            outputs(PARENT_COIN - FEE),
            fee(FEE),
            collateral(collateralTxId),
            subTransactions(sub)));
  }

  private static void assertBadCollateral(Runnable run) {
    ValidationException e = assertThrows(ValidationException.class, run::run);
    assertTrue(
        e.getMessage().contains("collateral input not found in UTxO"),
        "expected the collateral-existence failure, was: " + e.getMessage());
  }

  // ------------------------------------------------------------------ refused ----

  /**
   * (−) Single level, chain-invalid arm, no redeemers: a nonexistent collateral input is refused.
   * Before the fix no rule resolved collateral on this path and the transaction was accepted.
   */
  @Test
  void singleLevelInvalidArmWithMissingCollateralIsRefused() {
    DijkstraTx.DecodedTransaction decoded = DijkstraTx.decodeTransaction(singleLevel(MISSING));
    assertBadCollateral(() -> validatorWithCollateral().validate(decoded, -1L, false));
  }

  /**
   * (−) Hierarchy with no redeemers at any level: a nonexistent parent collateral input is refused.
   * Before the fix neither {@code requireCollateralRules} nor the resolve check ran and the
   * hierarchy was accepted.
   */
  @Test
  void hierarchyWithoutRedeemersWithMissingCollateralIsRefused() {
    DijkstraTx.DecodedTransaction decoded = DijkstraTx.decodeTransaction(hierarchy(MISSING));
    assertBadCollateral(() -> validatorWithCollateral().validate(decoded));
  }

  // ------------------------------------------------------------------ accepted ----

  /** (+) The same single-level transaction is accepted when its collateral resolves. */
  @Test
  void singleLevelInvalidArmWithResolvingCollateralIsAccepted() {
    DijkstraLedgerValidator v = validatorWithCollateral();
    DijkstraTx.DecodedTransaction decoded = DijkstraTx.decodeTransaction(singleLevel(GOOD));
    assertDoesNotThrow(() -> v.validate(decoded, -1L, false));
  }

  /** (+) The same hierarchy is accepted when its collateral resolves. */
  @Test
  void hierarchyWithoutRedeemersWithResolvingCollateralIsAccepted() {
    DijkstraLedgerValidator v = validatorWithCollateral();
    DijkstraTx.DecodedTransaction decoded = DijkstraTx.decodeTransaction(hierarchy(GOOD));
    assertDoesNotThrow(() -> validator(utxoWithCollateral()).validate(decoded));
    assertDoesNotThrow(() -> v.validate(decoded));
  }
}
