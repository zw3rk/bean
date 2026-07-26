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

  private final DexOrderLookup orderLookup;

  public PendingOrderDetector() {
    this(DexOrderRegistry.mainnet());
  }

  /** Compatibility bridge for bean-index callers; removed with the atomic module cut. */
  @Deprecated(forRemoval = true)
  public PendingOrderDetector(DexRegistry registry) {
    this((DexOrderLookup) registry);
  }

  public PendingOrderDetector(DexOrderLookup orderLookup) {
    this.orderLookup = Objects.requireNonNull(orderLookup, "orderLookup");
  }

  /** Detect orders in immutable, owner-neutral output values. */
  public List<PendingDexOrder> detect(List<PendingOrderOutput> outputs, String txId) {
    List<PendingDexOrder> orders = new ArrayList<>();
    for (int i = 0; i < outputs.size(); i++) {
      PendingOrderOutput output = outputs.get(i);
      Optional<DexOrderDef> def = orderLookup.findOrder(output.address());
      if (def.isPresent()) {
        byte[] inline = output.inlineDatum().orElse(null);
        Optional<DexOrderIntent> intent =
            def.get().decodeOrderIntent(output.value(), output.coin(), inline);
        orders.add(
            new PendingDexOrder(
                def.get().dex(),
                txId,
                i,
                output.value(),
                output.coin(),
                Optional.ofNullable(inline),
                intent));
      }
    }
    return List.copyOf(orders);
  }

  /** Compatibility bridge from ledger transactions; removed with the atomic module cut. */
  @Deprecated(forRemoval = true)
  public List<PendingDexOrder> detect(Transaction tx, String txId) {
    return detect(
        tx.outputs().stream()
            .map(
                output ->
                    new PendingOrderOutput(
                        output.address(),
                        output.value().multiAsset(),
                        output.value().coin(),
                        Optional.ofNullable(
                            output.datum() == null ? null : output.datum().inline())))
            .toList(),
        txId);
  }
}
