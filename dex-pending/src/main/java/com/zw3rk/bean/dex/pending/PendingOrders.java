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

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/**
 * The real-time pending-swap overlay's pure logic (ADR-0028 P4.T4.2/T4.3): shape a {@link
 * PendingDexOrder} into a stable consumed-output key and reconcile pending orders against their
 * on-chain fate. Transport serialization belongs to the sentry-ingest adapter.
 */
public final class PendingOrders {

  private PendingOrders() {}

  /** A pending order's UTxO key ({@code txId#index}) — matched against the consumed-output set. */
  public static String key(PendingDexOrder order) {
    return key(order.txId(), order.outputIndex());
  }

  /** A raw consumed-output key without exposing a ledger transaction input in the narrow API. */
  public static String key(byte[] txId, long outputIndex) {
    return key(HexFormat.of().formatHex(txId), outputIndex);
  }

  private static String key(String txId, long outputIndex) {
    return txId + "#" + outputIndex;
  }

  /** Split pending orders into those a batcher already consumed (filled) vs still open. */
  public static Reconciliation reconcile(List<PendingDexOrder> pending, Set<String> consumedKeys) {
    List<PendingDexOrder> filled = new ArrayList<>();
    List<PendingDexOrder> open = new ArrayList<>();
    for (PendingDexOrder order : pending) {
      (consumedKeys.contains(key(order)) ? filled : open).add(order);
    }
    return new Reconciliation(filled, open);
  }

  /** The reconciliation outcome: orders a batcher filled vs those still open. */
  public record Reconciliation(List<PendingDexOrder> filled, List<PendingDexOrder> open) {}
}
