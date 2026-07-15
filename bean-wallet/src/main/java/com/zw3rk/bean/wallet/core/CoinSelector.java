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
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * UTxO coin selection: choose inputs to cover a target ADA amount + fee. Implements largest-first
 * algorithm with internal retry.
 */
public final class CoinSelector {

  private CoinSelector() {}

  public record Utxo(byte[] txId, int index, long lovelace, byte[] address) {
    /** Defensively copy the byte[] components; accessors return the internal (read-only) arrays. */
    public Utxo {
      txId = txId == null ? null : txId.clone();
      address = address == null ? null : address.clone();
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof Utxo u
          && Arrays.equals(txId, u.txId)
          && index == u.index
          && lovelace == u.lovelace
          && Arrays.equals(address, u.address);
    }

    @Override
    public int hashCode() {
      int result = Arrays.hashCode(txId);
      result = 31 * result + Integer.hashCode(index);
      result = 31 * result + Long.hashCode(lovelace);
      result = 31 * result + Arrays.hashCode(address);
      return result;
    }
  }

  public record Selection(List<Utxo> inputs, long totalLovelace, long change, long fee) {}

  private static final Comparator<Utxo> BY_LARGEST =
      Comparator.comparingLong(Utxo::lovelace).reversed();

  /**
   * Largest-first selection: sort UTxOs by value descending, take until the target is met. If
   * change goes negative, retry by including one more UTxO. Empty when the inputs cannot cover the
   * target plus the estimated fee (the sole failure mode — insufficient funds).
   */
  public static Optional<Selection> largestFirst(
      List<Utxo> utxos, long targetLovelace, long feePerByte) {
    List<Utxo> sorted = new ArrayList<>(utxos);
    sorted.sort(BY_LARGEST);
    long total = 0;
    int used = 0;
    for (int i = 0; i < sorted.size(); i++) {
      if (total >= targetLovelace) break;
      total += sorted.get(i).lovelace();
      used = i + 1;
    }
    if (total < targetLovelace) return Optional.empty();
    List<Utxo> selected = new ArrayList<>(sorted.subList(0, used));
    long fee = estimateFee(selected.size(), 2, feePerByte);
    long change = total - targetLovelace - fee;
    while (change < 0 && used < sorted.size()) {
      Utxo next = sorted.get(used);
      selected.add(next);
      total += next.lovelace();
      used++;
      fee = estimateFee(selected.size(), 2, feePerByte);
      change = total - targetLovelace - fee;
    }
    if (change < 0) return Optional.empty();
    return Optional.of(new Selection(selected, total, change, fee));
  }

  private static long estimateFee(int inputCount, int outputCount, long feePerByte) {
    // Per-input byte cost: the input in the body (txid 32B + index, ~40B) PLUS the vkey witness
    // Signer emits for it (vkey 32B + signature 64B + map/array framing, ~100B) — ~145B in all. The
    // old estimate charged only 42B/input (body only, no witness), under-counting ~3.4× so that a
    // wallet of many small UTxOs selected too few inputs; TransactionBuilder.build then re-selects
    // against the exact CBOR fee, but a closer estimate here keeps that fixpoint to one round.
    long txSize = 200 + inputCount * 145L + outputCount * 57L;
    return txSize * feePerByte;
  }
}
