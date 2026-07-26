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
package com.zw3rk.bean.dex.pending;

import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.util.Objects;
import java.util.Optional;

/**
 * A DEX swap order observed in a transaction — its output at a known order/batcher script (ADR-0028
 * P4). When the transaction is still in the <b>mempool</b> (the sentry's inbound capture), this is
 * a <em>pending</em> swap: a leading signal of a trade about to be batched, before it confirms. The
 * {@code datum} is the order's intent (decoded by the DEX's order schema; inline datums are visible
 * pre-confirmation, hashed ones only once spent).
 */
public record PendingDexOrder(
    Dex dex,
    String txId,
    int outputIndex,
    MultiAsset value,
    long coin,
    Optional<byte[]> datum,
    Optional<DexOrderIntent> intent) {

  public PendingDexOrder {
    dex = Objects.requireNonNull(dex, "dex");
    txId = Objects.requireNonNull(txId, "txId");
    value = Objects.requireNonNull(value, "value");
    datum =
        datum == null
            ? Optional.empty()
            : datum.map(bytes -> Objects.requireNonNull(bytes, "datum value").clone());
    intent = intent == null ? Optional.empty() : intent;
  }

  public PendingDexOrder(
      Dex dex, String txId, int outputIndex, MultiAsset value, long coin, Optional<byte[]> datum) {
    this(dex, txId, outputIndex, value, coin, datum, Optional.empty());
  }

  @Override
  public Optional<byte[]> datum() {
    return datum.map(byte[]::clone);
  }
}
