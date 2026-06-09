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

/**
 * Builds Conway transactions: coin selection, CBOR encoding, fee estimation.
 *
 * <p>Flow:
 * 1. Select UTxOs to cover the output amount + estimated fee
 * 2. Build the transaction body with a placeholder fee (0)
 * 3. Serialize → measure size → compute min fee
 * 4. Rebuild with the correct fee
 */
public final class TransactionBuilder {

  private TransactionBuilder() {}

  /** Build a simple payment transaction.
   *
   * @param utxos available UTxOs (from the wallet)
   * @param recipientAddr raw address bytes (Bech32-decoded CIP-0019 payload)
   * @param recipientAmount lovelace to send
   * @param changeAddr raw address bytes for change
   * @param minFeeA linear fee coefficient (from protocol params)
   * @param minFeeB constant fee (from protocol params)
   * @param ttlSlot optional time-to-live slot (0 to omit)
   * @return a built (unsigned) transaction, or null if insufficient funds
   */
  public static BuiltTransaction build(
      List<CoinSelector.Utxo> utxos,
      byte[] recipientAddr, long recipientAmount,
      byte[] changeAddr,
      long minFeeA, long minFeeB,
      long ttlSlot) {

    // Phase 1: estimate fee with a conservative overshoot, select UTxOs
    long estimatedFee = minFeeB + estimateSize(utxos.size(), 2) * minFeeA;
    long target = recipientAmount + estimatedFee;
    CoinSelector.Selection selection = CoinSelector.largestFirst(utxos, target, minFeeA);
    if (selection == null) {
      selection = CoinSelector.largestFirst(utxos, recipientAmount + minFeeB, minFeeA);
      if (selection == null) {
        return null; // insufficient funds
      }
    }

    // Phase 2: build with placeholder fee, measure, rebuild
    List<TxCborEncoder.TxInput> txIns = new ArrayList<>();
    for (CoinSelector.Utxo u : selection.inputs()) {
      txIns.add(new TxCborEncoder.TxInput(u.txId(), u.index()));
    }

    // Build with placeholder fee 0 to measure size
    byte[] draftBody = TxCborEncoder.encodeTxBody(
        txIns, recipientAddr, recipientAmount,
        changeAddr, 0, // placeholder change — will recalc
        0, // placeholder fee
        ttlSlot);

    // Compute actual fee
    long actualFee = minFeeB + draftBody.length * minFeeA;

    // Compute actual change
    long change = selection.totalLovelace() - recipientAmount - actualFee;
    if (change < 0) {
      return null; // insufficient funds after fee
    }

    // Build final body with correct fee and change
    byte[] body = TxCborEncoder.encodeTxBody(
        txIns, recipientAddr, recipientAmount,
        changeAddr, change,
        actualFee,
        ttlSlot);

    return new BuiltTransaction(body, txIns, selection.inputs(), actualFee,
        selection.totalLovelace(), change, ttlSlot);
  }

  /** Estimate the serialized transaction size for fee calculation. */
  private static long estimateSize(int inputCount, int outputCount) {
    return 200 + inputCount * 42L + outputCount * 57L;
  }
}
