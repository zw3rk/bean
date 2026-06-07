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
import java.util.Set;

/**
 * Applies transactions forward against a UTxO set, enforcing the phase-1 checks
 * we have so far: every regular input must exist in the UTxO, and every vkey
 * witness must verify over the transaction id. On success the inputs are spent
 * and the outputs added (so a later transaction in the same block can spend an
 * earlier one's output).
 *
 * <p>Not yet enforced: value preservation and min-fee (need TxOut values, which
 * are the MemPack-compact part of the snapshot, and an exact tx size), and
 * collateral handling for phase-2-failed transactions (callers skip those).
 */
public final class LedgerValidator {

  private final Set<Transaction.Input> utxo;
  private final ProtocolParams pparams; // null => skip the min-fee check

  /** Wrap a (mutable) UTxO key set — typically loaded from a snapshot. */
  public LedgerValidator(Set<Transaction.Input> utxo) {
    this(utxo, null);
  }

  /** As above, with protocol parameters so the min-fee rule is enforced. */
  public LedgerValidator(Set<Transaction.Input> utxo, ProtocolParams pparams) {
    this.utxo = utxo;
    this.pparams = pparams;
  }

  /**
   * Validate and apply a block transaction: inputs must exist, the fee must
   * cover the linear min-fee for the (reconstructed) tx size, and every vkey
   * witness must verify; then spend inputs and add outputs.
   */
  public void applyBlockTransaction(ConwayBlockBody.BlockTransaction blockTx) {
    Transaction tx = blockTx.tx();
    for (Transaction.Input input : tx.inputs()) {
      if (!utxo.contains(input)) {
        throw new ValidationException("input not found in UTxO: " + input);
      }
    }
    if (pparams != null) {
      long minFee = pparams.minFee(blockTx.size());
      if (tx.fee() < minFee) {
        throw new ValidationException(
            "fee " + tx.fee() + " below min-fee " + minFee + " for tx " + HexFormat.of().formatHex(tx.txId()));
      }
    }
    if (!Witnessing.vkeyWitnessesValid(tx, blockTx.witnessSet())) {
      throw new ValidationException("invalid vkey witness in tx " + HexFormat.of().formatHex(tx.txId()));
    }
    spendAndProduce(tx);
  }

  /** Validate then apply a transaction, mutating the UTxO. Throws on a rule violation. */
  public void applyTransaction(Transaction tx, WitnessSet witnessSet) {
    for (Transaction.Input input : tx.inputs()) {
      if (!utxo.contains(input)) {
        throw new ValidationException("input not found in UTxO: " + input);
      }
    }
    if (!Witnessing.vkeyWitnessesValid(tx, witnessSet)) {
      throw new ValidationException("invalid vkey witness in tx " + HexFormat.of().formatHex(tx.txId()));
    }
    spendAndProduce(tx);
  }

  private void spendAndProduce(Transaction tx) {
    for (Transaction.Input input : tx.inputs()) {
      utxo.remove(input);
    }
    for (int index = 0; index < tx.outputs().size(); index++) {
      utxo.add(new Transaction.Input(tx.txId(), index));
    }
  }

  public boolean contains(Transaction.Input input) {
    return utxo.contains(input);
  }

  public int utxoSize() {
    return utxo.size();
  }
}
