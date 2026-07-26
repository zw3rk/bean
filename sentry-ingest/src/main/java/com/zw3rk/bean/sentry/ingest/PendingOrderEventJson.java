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
package com.zw3rk.bean.sentry.ingest;

import com.zw3rk.bean.dex.pending.DexOrderIntent;
import com.zw3rk.bean.dex.pending.PendingDexOrder;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.time.Instant;
import java.util.Optional;

/** Sentry transport adapter for pending-order stream JSON. */
final class PendingOrderEventJson {

  private PendingOrderEventJson() {}

  static String pending(String network, PendingDexOrder order, long observedAtUnixNanos) {
    return event(network, order, "pending", observedAtUnixNanos);
  }

  static String event(
      String network, PendingDexOrder order, String status, long observedAtUnixNanos) {
    return "{"
        + "\"network\":"
        + quote(network)
        + ",\"status\":"
        + quote(status)
        + ",\"dex\":"
        + quote(order.dex().name())
        + ",\"tx_id\":"
        + quote(order.txId())
        + ",\"output_index\":"
        + order.outputIndex()
        + ",\"coin\":"
        + order.coin()
        + observedAt(observedAtUnixNanos).map(t -> ",\"last_seen\":" + quote(t)).orElse("")
        + order.intent().map(intent -> ",\"intent\":" + intentJson(intent)).orElse("")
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
        + intent.poolId().map(pool -> ",\"pool_id\":" + quote(pool)).orElse("")
        + ",\"offer\":"
        + amountJson(intent.offer())
        + ",\"minimum_receive\":"
        + amountJson(intent.minimumReceive())
        + intent.direction().map(direction -> ",\"direction\":" + quote(direction)).orElse("")
        + "}";
  }

  private static String amountJson(DexOrderIntent.AssetAmount amount) {
    return "{"
        + "\"asset\":"
        + quote(amount.asset().map(AssetId::toString).orElse("lovelace"))
        + ",\"amount\":"
        + quote(amount.amount().toString())
        + "}";
  }

  private static String quote(String value) {
    StringBuilder result = new StringBuilder(value.length() + 2).append('"');
    for (int i = 0; i < value.length(); i++) {
      char character = value.charAt(i);
      switch (character) {
        case '"' -> result.append("\\\"");
        case '\\' -> result.append("\\\\");
        case '\b' -> result.append("\\b");
        case '\f' -> result.append("\\f");
        case '\n' -> result.append("\\n");
        case '\r' -> result.append("\\r");
        case '\t' -> result.append("\\t");
        default -> {
          if (character < 0x20) {
            result.append(String.format("\\u%04x", (int) character));
          } else {
            result.append(character);
          }
        }
      }
    }
    return result.append('"').toString();
  }
}
