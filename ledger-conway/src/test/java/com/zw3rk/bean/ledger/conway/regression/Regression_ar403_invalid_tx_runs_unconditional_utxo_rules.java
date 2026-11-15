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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression (AR4-03): a chain-invalid ({@code is_valid=false}) transaction skipped every UTXO rule
 * that upstream runs UNCONDITIONALLY before the is_valid split — bad-inputs (spend∪ref existence),
 * input-set-empty, wrong-network, output-too-small. So an invalid tx whose regular input does not
 * exist consumed only its collateral in bean while invalidating the whole block upstream: a mempool
 * accept-divergence and, if bean forges it, a packed chain-invalid block that self-orphans.
 *
 * <p>bean now runs {@code requireInputs} / {@code requireNetwork} / {@code requireBodyNetworkId} /
 * {@code requireMinUtxo} before the split. No false-reject on a canonical followed block: the
 * network already validated these, so they pass by construction; only adversarial txs are rejected.
 */
final class Regression_ar403_invalid_tx_runs_unconditional_utxo_rules {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction.Output output(long coin) {
    return new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(coin));
  }

  private static ConwayBlockBody.BlockTransaction invalidBlockTx(Transaction tx) {
    return new ConwayBlockBody.BlockTransaction(
        tx, filled(20, 0), new WitnessSet(List.of()), filled(10, 0), null, false);
  }

  /**
   * (−) A chain-invalid tx whose REGULAR input is absent from the UTxO (only its collateral exists).
   * Before AR4-03 bean silently consumed the collateral and moved on; upstream fails BadInputsUTxO
   * over spend∪coll∪ref and invalidates the block.
   */
  @Test
  void invalidTxWithMissingRegularInputIsRejected() {
    Transaction.Input missingRegular = new Transaction.Input(filled(32, 0x01), 0);
    Transaction.Input collateralIn = new Transaction.Input(filled(32, 0x02), 0);
    byte[] txId = Blake2b.hash256(new byte[] {43, 1});
    Transaction.Collateral collateral = new Transaction.Collateral(List.of(collateralIn), null, 0);
    Transaction tx =
        new Transaction(
            txId, List.of(missingRegular), List.of(output(1_000_000)), 0, 0, 0,
            Certificates.NONE, collateral);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(collateralIn, UtxoEntry.ofCoin(5_000_000)); // collateral present; regular absent
    assertThrows(
        ValidationException.class,
        () -> new LedgerValidator(utxo).applyBlockTransaction(invalidBlockTx(tx)),
        "an invalid tx with an absent regular input is BadInputsUTxO — must be rejected");
  }

  /**
   * (+) A chain-invalid tx whose inputs all EXIST (the canonical case a real block carries) still
   * applies: only its collateral is consumed, exactly as before.
   */
  @Test
  void invalidTxWithPresentInputsStillAppliesCollateralOnly() {
    Transaction.Input regular = new Transaction.Input(filled(32, 0x03), 0);
    Transaction.Input collateralIn = new Transaction.Input(filled(32, 0x04), 0);
    byte[] txId = Blake2b.hash256(new byte[] {43, 2});
    Transaction.Collateral collateral = new Transaction.Collateral(List.of(collateralIn), null, 0);
    Transaction tx =
        new Transaction(
            txId, List.of(regular), List.of(output(1_000_000)), 0, 0, 0,
            Certificates.NONE, collateral);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(regular, UtxoEntry.ofCoin(2_000_000));
    utxo.put(collateralIn, UtxoEntry.ofCoin(5_000_000));
    LedgerValidator v = new LedgerValidator(utxo);
    assertDoesNotThrow(
        () -> v.applyBlockTransaction(invalidBlockTx(tx)),
        "a canonical invalid tx with present inputs still applies (collateral consumed)");
  }

  /** (−) A chain-invalid tx with NO inputs at all is InputSetEmptyUTxO — now rejected. */
  @Test
  void invalidTxWithNoInputsIsRejected() {
    Transaction.Input collateralIn = new Transaction.Input(filled(32, 0x05), 0);
    byte[] txId = Blake2b.hash256(new byte[] {43, 3});
    Transaction.Collateral collateral = new Transaction.Collateral(List.of(collateralIn), null, 0);
    Transaction tx =
        new Transaction(
            txId, List.of(), List.of(output(1_000_000)), 0, 0, 0, Certificates.NONE, collateral);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(collateralIn, UtxoEntry.ofCoin(5_000_000));
    assertThrows(
        ValidationException.class,
        () -> new LedgerValidator(utxo).applyBlockTransaction(invalidBlockTx(tx)),
        "an invalid tx with no regular inputs is InputSetEmptyUTxO");
  }
}
