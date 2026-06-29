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
package com.zw3rk.bean.index.dex;

import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Detects DEX swap orders posted by a transaction — outputs at a known order/batcher script
 * (ADR-0028 P4.T4.1). Run over mempool transactions (the sentry's inbound capture), it yields the
 * <b>pending</b> swaps about to be batched — the real-time/leading overlay the sentry adds over the
 * confirmed chain. Pure per-transaction; the live mempool feed (which orders to scan) is gated on
 * the sentry inbound fix ({@code [[sentry-mempool-capture-inbound]]}), and the per-order intent
 * decode reuses the DEX order-datum schemas.
 */
public final class PendingOrderDetector {

  private final DexRegistry registry;

  public PendingOrderDetector() {
    this(DexRegistry.mainnet());
  }

  public PendingOrderDetector(MinswapV2PoolPairResolver minswapV2PoolPairResolver) {
    this(
        new DexRegistry(
            List.of(
                new MinswapV1(),
                new MinswapV2(minswapV2PoolPairResolver),
                new SundaeSwapV3(),
                new WingRidersV2())));
  }

  public PendingOrderDetector(DexRegistry registry) {
    this.registry = Objects.requireNonNull(registry, "registry");
  }

  /** The DEX orders {@code tx} posts (an output at a recognised order/batcher address). */
  public List<PendingDexOrder> detect(Transaction tx, String txId) {
    List<PendingDexOrder> orders = new ArrayList<>();
    List<Transaction.Output> outputs = tx.outputs();
    for (int i = 0; i < outputs.size(); i++) {
      Transaction.Output out = outputs.get(i);
      Optional<DexDef> def = registry.orderDexOf(out.address());
      if (def.isPresent()) {
        byte[] inline = out.datum() == null ? null : out.datum().inline();
        Optional<DexOrderIntent> intent =
            def.get().decodeOrderIntent(out.value().multiAsset(), out.value().coin(), inline);
        orders.add(
            new PendingDexOrder(
                def.get().dex(),
                txId,
                i,
                out.value().multiAsset(),
                out.value().coin(),
                Optional.ofNullable(inline),
                intent));
      }
    }
    return orders;
  }
}
