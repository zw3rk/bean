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
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * The real-time pending-swap overlay's pure logic (ADR-0028 P4.T4.2/T4.3): shape a {@link
 * PendingDexOrder} into a stream event ({@link #eventJson}), and reconcile pending orders against
 * their on-chain fate ({@link #reconcile}) — an order whose output a batcher already consumed is
 * <b>filled</b>, the rest are still open (or will expire). The Worker/DO stream endpoint and Java
 * ingest pusher are wired; proving it end-to-end is gated on live inbound mempool traffic (the
 * sentry inbound fix, {@code [[sentry-mempool-capture-inbound]]}).
 */
public final class PendingOrders {

  private PendingOrders() {}

  /** The stream event for a pending order (the overlay payload). All values are safe scalars. */
  public static String eventJson(String network, PendingDexOrder order) {
    return eventJson(network, order, "pending");
  }

  /** The stream event for a pending order, carrying the capture-time timestamp. */
  public static String eventJson(String network, PendingDexOrder order, long observedAtUnixNanos) {
    return eventJson(network, order, "pending", observedAtUnixNanos);
  }

  /** The stream event for an order status update (pending/filled/expired overlay payload). */
  public static String eventJson(String network, PendingDexOrder order, String status) {
    return eventJson(network, order, status, Optional.empty());
  }

  /** The stream event for an order status update, carrying the capture-time timestamp. */
  public static String eventJson(
      String network, PendingDexOrder order, String status, long observedAtUnixNanos) {
    return eventJson(network, order, status, observedAt(observedAtUnixNanos));
  }

  private static String eventJson(
      String network, PendingDexOrder order, String status, Optional<String> lastSeen) {
    return "{"
        + "\"network\":\""
        + network
        + "\",\"status\":\""
        + status
        + "\",\"dex\":\""
        + order.dex().name()
        + "\",\"tx_id\":\""
        + order.txId()
        + "\",\"output_index\":"
        + order.outputIndex()
        + ",\"coin\":"
        + order.coin()
        + lastSeen.map(t -> ",\"last_seen\":" + quote(t)).orElse("")
        + order.intent().map(i -> ",\"intent\":" + intentJson(i)).orElse("")
        + "}";
  }

  private static Optional<String> observedAt(long observedAtUnixNanos) {
    if (observedAtUnixNanos <= 0) {
      return Optional.empty();
    }
    long seconds = Math.floorDiv(observedAtUnixNanos, 1_000_000_000L);
    int nanos = (int) Math.floorMod(observedAtUnixNanos, 1_000_000_000L);
    return Optional.of(Instant.ofEpochSecond(seconds, nanos).toString());
  }

  private static String intentJson(DexOrderIntent intent) {
    return "{"
        + "\"kind\":"
        + quote(intent.kind())
        + intent.poolId().map(p -> ",\"pool_id\":" + quote(p)).orElse("")
        + ",\"offer\":"
        + amountJson(intent.offer())
        + ",\"minimum_receive\":"
        + amountJson(intent.minimumReceive())
        + intent.direction().map(d -> ",\"direction\":" + quote(d)).orElse("")
        + "}";
  }

  private static String amountJson(DexOrderIntent.AssetAmount amount) {
    return "{"
        + "\"asset\":"
        + quote(assetId(amount.asset()))
        + ",\"amount\":"
        + quote(amount.amount().toString())
        + "}";
  }

  private static String assetId(Optional<com.zw3rk.bean.ledger.conway.AssetId> asset) {
    return asset.map(com.zw3rk.bean.ledger.conway.AssetId::toString).orElse("lovelace");
  }

  private static String quote(String value) {
    StringBuilder b = new StringBuilder(value.length() + 2).append('"');
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      switch (c) {
        case '"' -> b.append("\\\"");
        case '\\' -> b.append("\\\\");
        case '\b' -> b.append("\\b");
        case '\f' -> b.append("\\f");
        case '\n' -> b.append("\\n");
        case '\r' -> b.append("\\r");
        case '\t' -> b.append("\\t");
        default -> {
          if (c < 0x20) {
            b.append(String.format("\\u%04x", (int) c));
          } else {
            b.append(c);
          }
        }
      }
    }
    return b.append('"').toString();
  }

  /** A pending order's UTxO key ({@code txId#index}) — matched against the consumed-output set. */
  public static String key(PendingDexOrder order) {
    return key(order.txId(), order.outputIndex());
  }

  /** A consumed ledger input key in the same stable form as {@link #key(PendingDexOrder)}. */
  @Deprecated(forRemoval = true)
  public static String key(Transaction.Input input) {
    return key(input.txId(), input.index());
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
