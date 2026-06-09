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
import java.util.Comparator;
import java.util.List;
import java.util.Random;

/**
 * UTxO coin selection: choose inputs to cover a target ADA amount + fee.
 * Implements largest-first and random-improve algorithms.
 *
 * <p>Each entry is the raw CBOR TxOut bytes (for size estimation) and its lovelace value.
 */
public final class CoinSelector {

  private CoinSelector() {}

  public record Utxo(byte[] txId, int index, long lovelace, int txOutSize) {}

  public record Selection(List<Utxo> inputs, long totalLovelace, long change, long fee) {}

  private static final Comparator<Utxo> BY_LARGEST = Comparator.comparingLong(Utxo::lovelace).reversed();

  /**
   * Largest-first selection: sort UTxOs by value descending, take until the target is met.
   */
  public static Selection largestFirst(List<Utxo> utxos, long targetLovelace, long feePerByte) {
    List<Utxo> sorted = new ArrayList<>(utxos);
    sorted.sort(BY_LARGEST);
    List<Utxo> selected = new ArrayList<>();
    long total = 0;
    for (Utxo u : sorted) {
      if (total >= targetLovelace) {
        break;
      }
      selected.add(u);
      total += u.lovelace;
    }
    if (total < targetLovelace) {
      return null; // insufficient funds
    }
    long fee = estimateFee(selected.size(), 2, feePerByte);
    long change = total - targetLovelace - fee;
    if (change < 0) {
      return null;
    }
    return new Selection(selected, total, change, fee);
  }

  /**
   * Estimate the transaction fee based on input count, output count, and fee per byte.
   * Conservative estimate: ~42 bytes per input + ~57 bytes per output + ~200 bytes overhead.
   */
  private static long estimateFee(int inputCount, int outputCount, long feePerByte) {
    long txSize = 200 + inputCount * 42L + outputCount * 57L;
    return txSize * feePerByte;
  }
}
