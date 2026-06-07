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

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Applies transactions forward against a UTxO ({@code TxIn -> coin}), enforcing
 * the Conway phase-1 checks implemented so far:
 *
 * <ul>
 *   <li><b>inputs exist</b> — every input is in the UTxO;
 *   <li><b>vkey witnesses</b> — every vkey witness verifies over the tx id, and
 *       every required signer (key-locked inputs' payment credentials plus the
 *       explicit required_signers) has a matching witness present;
 *   <li><b>value conservation</b> (ADA) — {@code Σ input coin + withdrawals +
 *       cert refunds == Σ output coin + fee + cert deposits + donation},
 *       including stake-key and explicit Conway certificate deposits;
 *   <li><b>min-fee</b> — {@code fee >= txSize*minFeeA + minFeeB} (when PParams given).
 * </ul>
 *
 * On success the inputs are spent and the outputs added, so a later transaction
 * in the same block can spend an earlier one's output. A transaction marked
 * invalid (phase-2-failed) instead consumes its collateral and produces its
 * collateral return, keeping the UTxO consistent. Multi-asset conservation is
 * not yet enforced; a tx carrying a pool registration is excluded from the
 * conservation check, because its deposit depends on registered-pool state we
 * do not track.
 */
public final class LedgerValidator {

  private final Map<Transaction.Input, UtxoEntry> utxo;
  private final ProtocolParams pparams; // null => skip the min-fee check

  /** Wrap a (mutable) UTxO map — typically loaded from a snapshot. */
  public LedgerValidator(Map<Transaction.Input, UtxoEntry> utxo) {
    this(utxo, null);
  }

  /** As above, with protocol parameters so the min-fee rule is enforced. */
  public LedgerValidator(Map<Transaction.Input, UtxoEntry> utxo, ProtocolParams pparams) {
    this.utxo = utxo;
    this.pparams = pparams;
  }

  /** Validate and apply a block transaction (all checks, incl. min-fee). */
  public void applyBlockTransaction(ConwayBlockBody.BlockTransaction blockTx) {
    if (!blockTx.valid()) {
      applyInvalid(blockTx); // phase-2-failed: collateral is consumed, not the inputs
      return;
    }
    Transaction tx = blockTx.tx();
    requireInputs(tx);
    requireWitnesses(tx, blockTx.witnessSet(), tx.inputs());
    requireValueConservation(tx);
    requireMinFee(tx, blockTx.size());
    spendAndProduce(tx);
  }

  /**
   * Apply a phase-2-failed (invalid) transaction. The script validation failed,
   * so the regular inputs/outputs are <em>not</em> applied; instead the
   * collateral inputs are consumed and the collateral return (if any) is
   * produced at {@code TxIx = number of regular outputs} (Babbage {@code
   * collOuts}). When a total-collateral coin is declared we also check the
   * collateral balance {@code Σ collateral inputs == collateral return + total}.
   */
  private void applyInvalid(ConwayBlockBody.BlockTransaction blockTx) {
    Transaction tx = blockTx.tx();
    Transaction.Collateral collateral = tx.collateral();
    if (collateral.inputs().isEmpty()) {
      throw new ValidationException("phase-2-failed tx has no collateral inputs: " + id(tx));
    }
    long collateralIn = 0;
    for (Transaction.Input input : collateral.inputs()) {
      UtxoEntry entry = utxo.get(input);
      if (entry == null) {
        throw new ValidationException("collateral input not found in UTxO: " + input);
      }
      collateralIn += entry.coin();
    }
    requireWitnesses(tx, blockTx.witnessSet(), collateral.inputs()); // collateral keys must sign
    long returned = collateral.returnOutput() == null ? 0 : collateral.returnOutput().value().coin();
    if (collateral.total() != 0 && collateralIn != returned + collateral.total()) {
      throw new ValidationException(
          "collateral not balanced (inputs "
              + collateralIn
              + " != return "
              + returned
              + " + total "
              + collateral.total()
              + ") in tx "
              + id(tx));
    }
    for (Transaction.Input input : collateral.inputs()) {
      utxo.remove(input);
    }
    if (collateral.returnOutput() != null) {
      utxo.put(new Transaction.Input(tx.txId(), tx.outputs().size()), entryOf(collateral.returnOutput()));
    }
  }

  private void requireMinFee(Transaction tx, long size) {
    if (pparams == null) {
      return;
    }
    long minFee = pparams.minFee(size);
    if (tx.fee() < minFee) {
      throw new ValidationException(
          "fee " + tx.fee() + " below min-fee " + minFee + " for tx " + id(tx));
    }
  }

  /** Validate (inputs, witnesses, conservation) and apply a bare transaction. */
  public void applyTransaction(Transaction tx, WitnessSet witnessSet) {
    requireInputs(tx);
    requireWitnesses(tx, witnessSet, tx.inputs());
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

  /**
   * Enforce vkey-witness validity and completeness. Every present witness must
   * be a valid signature over the tx id; and every required signer must have a
   * matching witness. The required signers are the key-hash payment credentials
   * of {@code spentInputs} (resolved against the UTxO; script-locked and Byron
   * inputs are not required to vkey-sign here) plus the explicit required_signers.
   */
  private void requireWitnesses(
      Transaction tx, WitnessSet witnessSet, List<Transaction.Input> spentInputs) {
    if (!Witnessing.vkeyWitnessesValid(tx, witnessSet)) {
      throw new ValidationException("invalid vkey witness in tx " + id(tx));
    }
    List<byte[]> required = new ArrayList<>();
    for (Transaction.Input input : spentInputs) {
      UtxoEntry entry = utxo.get(input);
      if (entry == null) {
        continue; // unresolved (bare test input / not present): no key-hash to require
      }
      Credential cred = entry.paymentCredential();
      if (cred != null && !cred.isScript()) {
        required.add(cred.hash()); // a key-locked input: its payment key must sign
      }
    }
    required.addAll(tx.requiredSigners());
    byte[] missing = Witnessing.firstMissingKeyHash(witnessSet, required);
    if (missing != null) {
      throw new ValidationException(
          "missing required vkey witness " + HexFormat.of().formatHex(missing) + " in tx " + id(tx));
    }
  }

  /**
   * ADA value conservation: {@code Σ input coin + withdrawals + cert refunds ==
   * Σ output coin + fee + cert deposits + donation}.
   *
   * <p>Conway reg/unreg/DRep certificates carry an <em>explicit</em> deposit
   * coin, so they are always accounted. Stake key registration/deregistration
   * move the {@code keyDeposit} protocol parameter (deterministic for a valid
   * tx); they are accounted when PParams are available, else the tx is skipped.
   * Pool registration only charges {@code poolDeposit} on the first registration
   * (a re-registration charges nothing), which depends on the registered-pool
   * set we do not track — so a tx carrying a pool registration is excluded.
   */
  private void requireValueConservation(Transaction tx) {
    Certificates certs = tx.certificates();
    if (certs.poolRegistration()) {
      return; // pool deposit is conditional on untracked registration state
    }
    long consumed = tx.withdrawals() + certs.explicitRefunds();
    for (Transaction.Input input : tx.inputs()) {
      consumed += utxo.get(input).coin(); // present: requireInputs ran first
    }
    long produced = tx.fee() + tx.donation() + certs.explicitDeposits();
    for (Transaction.Output output : tx.outputs()) {
      produced += output.value().coin();
    }
    if (certs.keyRegistrations() != 0 || certs.keyDeregistrations() != 0) {
      if (pparams == null) {
        return; // key deposits need the keyDeposit protocol parameter
      }
      produced += (long) certs.keyRegistrations() * pparams.keyDeposit();
      consumed += (long) certs.keyDeregistrations() * pparams.keyDeposit();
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
      utxo.put(new Transaction.Input(tx.txId(), index), entryOf(tx.outputs().get(index)));
    }
  }

  /** Build a UTxO entry from a produced output (coin + resolved payment credential). */
  private static UtxoEntry entryOf(Transaction.Output output) {
    return new UtxoEntry(output.value().coin(), Addresses.paymentCredentialOf(output.address()));
  }

  private static String id(Transaction tx) {
    return HexFormat.of().formatHex(tx.txId());
  }
}
