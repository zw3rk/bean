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
package com.zw3rk.bean.wallet.core;

import java.util.ArrayList;
import java.util.List;

/** Builds Conway transactions: coin selection, CBOR encoding, fee estimation. */
public final class TransactionBuilder {

  private TransactionBuilder() {}

  public static final long DEFAULT_MIN_FEE_A = 44;
  public static final long DEFAULT_MIN_FEE_B = 155381;
  // A non-zero change output below this is dust and would be rejected on-chain (min-UTxO). 1 ADA is
  // a safe conservative threshold for an ada-only output under current Conway protocol parameters.
  public static final long MIN_UTXO_LOVELACE = 1_000_000;

  public static BuiltTransaction build(
      List<CoinSelector.Utxo> utxos,
      byte[] recipientAddr,
      long recipientAmount,
      byte[] changeAddr,
      long minFeeA,
      long minFeeB,
      long ttlSlot) {

    // Single coin-selection call; CoinSelector retries internally.
    CoinSelector.Selection selection =
        CoinSelector.largestFirst(utxos, recipientAmount + minFeeB, minFeeA);
    if (selection == null) return null;

    List<TxCborEncoder.TxInput> txIns = new ArrayList<>();
    for (CoinSelector.Utxo u : selection.inputs()) {
      txIns.add(new TxCborEncoder.TxInput(u.txId(), u.index()));
    }
    // Canonical CBOR ordering: sort inputs by (txId, index)
    txIns.sort(
        (a, b) -> {
          int cmp = java.util.Arrays.compareUnsigned(a.txId(), b.txId());
          return cmp != 0 ? cmp : Integer.compare(a.index(), b.index());
        });

    // The fee is paid on the full signed transaction (minFeeB + minFeeA * size), not just the body.
    // The witness set is deterministic: Ed25519 vkeys (32B) and signatures (64B) are fixed-size and
    // Signer emits exactly one vkey witness per input, so a correctly-sized dummy witness set
    // yields
    // the byte-exact size. We size against the min-fee form (the 3-element [body, wits, is_valid]
    // encoding the node charges the fee against — see TxCborEncoder.minFeeSize), so the fee is the
    // exact minimum: no estimate and no safety margin, which would overpay on every transaction.
    List<TxCborEncoder.VkeyWitness> dummyWitnesses = new ArrayList<>(txIns.size());
    for (int i = 0; i < txIns.size(); i++) {
      dummyWitnesses.add(new TxCborEncoder.VkeyWitness(new byte[32], new byte[64]));
    }
    byte[] witnessSet = TxCborEncoder.encodeWitnessSet(dummyWitnesses);

    // Iterate fee until CBOR size stabilises (max 10 rounds).
    long fee = 0;
    long change;
    for (int iter = 0; iter < 10; iter++) {
      long prevFee = fee;
      change = selection.totalLovelace() - recipientAmount - fee;
      if (change < 0) return null;
      byte[] body =
          TxCborEncoder.encodeTxBody(
              txIns,
              recipientAddr,
              recipientAmount,
              changeAddr,
              change > 0 ? change : 0,
              fee,
              ttlSlot);
      long signedSize = TxCborEncoder.minFeeSize(body, witnessSet);
      fee = minFeeB + signedSize * minFeeA;
      if (fee == prevFee) {
        change = selection.totalLovelace() - recipientAmount - fee;
        byte[] finalBody =
            TxCborEncoder.encodeTxBody(
                txIns,
                recipientAddr,
                recipientAmount,
                changeAddr,
                change > 0 ? change : 0,
                fee,
                ttlSlot);
        return new BuiltTransaction(
            finalBody, txIns, selection.inputs(), fee, selection.totalLovelace(), change, ttlSlot);
      }
    }
    return null;
  }

  /**
   * Build a transaction spending EXACTLY the provided inputs (manual coin control — no
   * sub-selection): every input is an input of the tx. When {@code sendAll} the recipient receives
   * the whole input value minus the fee and there is no change output; otherwise the recipient
   * receives {@code recipientAmount} and the remainder (minus fee) returns to {@code changeAddr}.
   * Returns {@code null} when the inputs can't cover the amount + fee, or when a partial send would
   * leave non-zero change below {@link #MIN_UTXO_LOVELACE} (dust the node would reject).
   */
  public static BuiltTransaction buildExplicit(
      List<CoinSelector.Utxo> inputs,
      byte[] recipientAddr,
      long recipientAmount,
      byte[] changeAddr,
      boolean sendAll,
      long minFeeA,
      long minFeeB,
      long ttlSlot) {
    if (inputs.isEmpty()) {
      return null;
    }
    long total = 0;
    List<TxCborEncoder.TxInput> txIns = new ArrayList<>();
    for (CoinSelector.Utxo u : inputs) {
      txIns.add(new TxCborEncoder.TxInput(u.txId(), u.index()));
      total += u.lovelace();
    }
    // Canonical CBOR ordering: sort inputs by (txId, index).
    txIns.sort(
        (a, b) -> {
          int cmp = java.util.Arrays.compareUnsigned(a.txId(), b.txId());
          return cmp != 0 ? cmp : Integer.compare(a.index(), b.index());
        });

    // One dummy vkey witness per input (the worst case — Signer dedupes identical keys), so the
    // sized fee always covers the real signed size. See build() for the fee-sizing rationale.
    List<TxCborEncoder.VkeyWitness> dummyWitnesses = new ArrayList<>(txIns.size());
    for (int i = 0; i < txIns.size(); i++) {
      dummyWitnesses.add(new TxCborEncoder.VkeyWitness(new byte[32], new byte[64]));
    }
    byte[] witnessSet = TxCborEncoder.encodeWitnessSet(dummyWitnesses);

    long fee = 0;
    for (int iter = 0; iter < 10; iter++) {
      long prevFee = fee;
      long amount = sendAll ? total - fee : recipientAmount;
      long change = sendAll ? 0 : total - recipientAmount - fee;
      if (amount <= 0 || change < 0) {
        return null;
      }
      byte[] body =
          TxCborEncoder.encodeTxBody(txIns, recipientAddr, amount, changeAddr, change, fee, ttlSlot);
      long signedSize = TxCborEncoder.minFeeSize(body, witnessSet);
      fee = minFeeB + signedSize * minFeeA;
      if (fee == prevFee) {
        amount = sendAll ? total - fee : recipientAmount;
        change = sendAll ? 0 : total - recipientAmount - fee;
        if (amount <= 0 || change < 0) {
          return null;
        }
        if (!sendAll && change > 0 && change < MIN_UTXO_LOVELACE) {
          return null; // dust change — caller should send more or select fewer inputs
        }
        byte[] finalBody =
            TxCborEncoder.encodeTxBody(
                txIns, recipientAddr, amount, changeAddr, change, fee, ttlSlot);
        return new BuiltTransaction(finalBody, txIns, inputs, fee, total, change, ttlSlot);
      }
    }
    return null;
  }
}
