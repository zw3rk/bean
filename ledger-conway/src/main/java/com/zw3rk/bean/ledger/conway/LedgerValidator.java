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
package com.zw3rk.bean.ledger.conway;

import java.util.HexFormat;
import java.util.Map;

/**
 * Applies transactions forward against a UTxO ({@code TxIn -> coin}), enforcing
 * the Conway phase-1 checks implemented so far:
 *
 * <ul>
 *   <li><b>inputs exist</b> — every input is in the UTxO;
 *   <li><b>vkey witnesses</b> — every vkey witness verifies over the tx id;
 *   <li><b>value conservation</b> (ADA) — for certificate-free transactions,
 *       {@code Σ input coin + withdrawals == Σ output coin + fee + donation};
 *   <li><b>min-fee</b> — {@code fee >= txSize*minFeeA + minFeeB} (when PParams given).
 * </ul>
 *
 * On success the inputs are spent and the outputs added, so a later transaction
 * in the same block can spend an earlier one's output. Certificate deposits,
 * collateral (for phase-2-failed txs), and multi-asset conservation are not yet
 * enforced; transactions with certificates skip the conservation check.
 */
public final class LedgerValidator {

  private final Map<Transaction.Input, Long> utxo;
  private final ProtocolParams pparams; // null => skip the min-fee check

  /** Wrap a (mutable) UTxO map — typically loaded from a snapshot. */
  public LedgerValidator(Map<Transaction.Input, Long> utxo) {
    this(utxo, null);
  }

  /** As above, with protocol parameters so the min-fee rule is enforced. */
  public LedgerValidator(Map<Transaction.Input, Long> utxo, ProtocolParams pparams) {
    this.utxo = utxo;
    this.pparams = pparams;
  }

  /** Validate and apply a block transaction (all checks, incl. min-fee). */
  public void applyBlockTransaction(ConwayBlockBody.BlockTransaction blockTx) {
    Transaction tx = blockTx.tx();
    requireInputs(tx);
    requireWitnesses(tx, blockTx.witnessSet());
    requireValueConservation(tx);
    if (pparams != null) {
      long minFee = pparams.minFee(blockTx.size());
      if (tx.fee() < minFee) {
        throw new ValidationException(
            "fee " + tx.fee() + " below min-fee " + minFee + " for tx " + id(tx));
      }
    }
    spendAndProduce(tx);
  }

  /** Validate (inputs, witnesses, conservation) and apply a bare transaction. */
  public void applyTransaction(Transaction tx, WitnessSet witnessSet) {
    requireInputs(tx);
    requireWitnesses(tx, witnessSet);
    requireValueConservation(tx);
    spendAndProduce(tx);
  }

  public boolean contains(Transaction.Input input) {
    return utxo.containsKey(input);
  }

  public int utxoSize() {
    return utxo.size();
  }

  private void requireInputs(Transaction tx) {
    for (Transaction.Input input : tx.inputs()) {
      if (!utxo.containsKey(input)) {
        throw new ValidationException("input not found in UTxO: " + input);
      }
    }
  }

  private void requireWitnesses(Transaction tx, WitnessSet witnessSet) {
    if (!Witnessing.vkeyWitnessesValid(tx, witnessSet)) {
      throw new ValidationException("invalid vkey witness in tx " + id(tx));
    }
  }

  /** ADA conservation for certificate-free transactions. */
  private void requireValueConservation(Transaction tx) {
    if (tx.hasCertificates()) {
      return; // deposits/refunds not yet accounted
    }
    long consumed = tx.withdrawals();
    for (Transaction.Input input : tx.inputs()) {
      consumed += utxo.get(input); // present: requireInputs ran first
    }
    long produced = tx.fee() + tx.donation();
    for (Transaction.Output output : tx.outputs()) {
      produced += output.value().coin();
    }
    if (consumed != produced) {
      throw new ValidationException(
          "value not conserved (consumed " + consumed + " != produced " + produced + ") in tx " + id(tx));
    }
  }

  private void spendAndProduce(Transaction tx) {
    for (Transaction.Input input : tx.inputs()) {
      utxo.remove(input);
    }
    for (int index = 0; index < tx.outputs().size(); index++) {
      utxo.put(new Transaction.Input(tx.txId(), index), tx.outputs().get(index).value().coin());
    }
  }

  private static String id(Transaction tx) {
    return HexFormat.of().formatHex(tx.txId());
  }
}
