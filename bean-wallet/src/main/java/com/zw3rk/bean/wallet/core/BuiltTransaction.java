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

import java.util.Arrays;
import java.util.List;

/**
 * A built (but unsigned) transaction, ready for signing.
 */
public record BuiltTransaction(
    byte[] bodyCbor,
    List<TxCborEncoder.TxInput> inputs,
    List<CoinSelector.Utxo> selectedUtxos,
    long fee,
    long totalInput,
    long change,
    long ttlSlot) {

  /** Defensively copy the raw body CBOR; the {@link #bodyCbor()} accessor returns the reference. */
  public BuiltTransaction {
    bodyCbor = bodyCbor == null ? null : bodyCbor.clone();
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof BuiltTransaction b
        && Arrays.equals(bodyCbor, b.bodyCbor)
        && fee == b.fee
        && totalInput == b.totalInput
        && change == b.change
        && ttlSlot == b.ttlSlot;
  }

  @Override
  public int hashCode() {
    return 31 * 31 * (31 * Arrays.hashCode(bodyCbor)
        + Long.hashCode(fee))
        + Long.hashCode(totalInput)
        + Long.hashCode(change)
        + Long.hashCode(ttlSlot);
  }
}
