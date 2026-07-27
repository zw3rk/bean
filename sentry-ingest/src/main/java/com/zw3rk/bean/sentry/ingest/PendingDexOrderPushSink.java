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

import com.zw3rk.bean.dex.pending.DexOrderRegistry;
import com.zw3rk.bean.dex.pending.MinswapV2PoolPairResolver;
import com.zw3rk.bean.dex.pending.PendingDexOrder;
import com.zw3rk.bean.dex.pending.PendingOrderDetector;
import com.zw3rk.bean.dex.pending.PendingOrderOutput;
import com.zw3rk.bean.dex.pending.PendingOrders;
import com.zw3rk.bean.kalxas.adapter.LedgerValueAdapter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import com.zw3rk.bean.sentry.event.BodyKeys;
import com.zw3rk.bean.sentry.event.SentryEvent;
import com.zw3rk.bean.sentry.event.SentryPayload;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/** Best-effort latency sink: mempool {@code TxBodySeen} → pending DEX order stream events. */
public final class PendingDexOrderPushSink implements MetadataSink {

  private static final int DEDUPE_MAX = 65_536;

  private final HttpClient http;
  private final String coordinatorUrl;
  private final String chainhubUrl;
  private final String bearer;
  private final Function<String, DexOrderRegistry> registryFactory;
  private final AutoCloseable registryCloseable;
  private final Map<String, Boolean> seen =
      new LinkedHashMap<>(1024, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
          return size() > DEDUPE_MAX;
        }
      };
  private final Map<String, PendingDexOrder> pending =
      new LinkedHashMap<>(1024, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, PendingDexOrder> eldest) {
          return size() > DEDUPE_MAX;
        }
      };
  private final Map<String, Long> consumed =
      new LinkedHashMap<>(1024, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
          return size() > DEDUPE_MAX;
        }
      };

  public PendingDexOrderPushSink(String coordinatorUrl, String chainhubUrl, String bearer) {
    this(coordinatorUrl, chainhubUrl, bearer, DexOrderRegistry::forNetwork, null);
  }

  public PendingDexOrderPushSink(
      String coordinatorUrl,
      String chainhubUrl,
      String bearer,
      MinswapV2PoolPairResolver minswapV2PoolPairResolver) {
    this(
        coordinatorUrl,
        chainhubUrl,
        bearer,
        registryFactory(minswapV2PoolPairResolver),
        closeable(minswapV2PoolPairResolver));
  }

  PendingDexOrderPushSink(
      String coordinatorUrl,
      String chainhubUrl,
      String bearer,
      Function<String, DexOrderRegistry> registryFactory) {
    this(coordinatorUrl, chainhubUrl, bearer, registryFactory, null);
  }

  private PendingDexOrderPushSink(
      String coordinatorUrl,
      String chainhubUrl,
      String bearer,
      Function<String, DexOrderRegistry> registryFactory,
      AutoCloseable registryCloseable) {
    this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    this.coordinatorUrl = trimSlash(coordinatorUrl);
    this.chainhubUrl = trimSlash(chainhubUrl);
    this.bearer = bearer == null ? "" : bearer;
    this.registryFactory = Objects.requireNonNull(registryFactory, "registryFactory");
    this.registryCloseable = registryCloseable;
  }

  @Override
  public void accept(SentryEvent event) {
    if (!(event.payload() instanceof SentryPayload.TxBodySeen tx)) {
      return;
    }
    if (tx.rawObjectKey() == null || tx.rawObjectKey().isBlank()) {
      return;
    }
    fetchRequest(tx.rawObjectKey())
        .ifPresent(
            req ->
                http.sendAsync(req, HttpResponse.BodyHandlers.ofByteArray())
                    .thenAccept(
                        resp -> handleFetched(event.network(), event.observedAtUnixNanos(), tx, resp))
                    .exceptionally(t -> null));
  }

  private void handleFetched(
      String network,
      long observedAtUnixNanos,
      SentryPayload.TxBodySeen seenTx,
      HttpResponse<byte[]> resp) {
    try {
      if (resp.statusCode() != 200) {
        return;
      }
      ConwayTx.DecodedTransaction decoded = ConwayTx.decodeTransaction(resp.body());
      LedgerTransactionProjection.TransactionView projected =
          LedgerTransactionProjection.fromEraNeutralStandalone(resp.body());
      String txId = HexFormat.of().formatHex(ConwayTx.txId(decoded.rawBody()));
      if (seenTx.txId().length > 0 && !txId.equals(HexFormat.of().formatHex(seenTx.txId()))) {
        return; // do not stream an order for a body whose announced id disagrees
      }
      reconcileConsumed(network, decoded.body(), observedAtUnixNanos);
      for (var order :
          new PendingOrderDetector(registryFactory.apply(network))
              .detect(
                  pendingOutputs(decoded.body(), projected),
                  txId)) {
        String key = network + ":" + PendingOrders.key(order);
        synchronized (seen) {
          if (seen.putIfAbsent(key, Boolean.TRUE) != null) {
            continue;
          }
        }
        Long consumedAtUnixNanos;
        synchronized (pending) {
          consumedAtUnixNanos = consumed.get(key);
          if (consumedAtUnixNanos == null) {
            pending.put(key, order);
          }
        }
        post(network, PendingOrderEventJson.pending(network, order, observedAtUnixNanos));
        if (consumedAtUnixNanos != null) {
          post(network, PendingOrderEventJson.event(network, order, "filled", consumedAtUnixNanos));
        }
      }
    } catch (RuntimeException ignored) {
      // Best-effort latency path: malformed txs and detector failures stay in the durable event
      // log.
    }
  }

  private static List<PendingOrderOutput> pendingOutputs(
      Transaction transaction, LedgerTransactionProjection.TransactionView projected) {
    List<Transaction.Output> rawOutputs = transaction.outputs();
    List<LedgerTransactionProjection.Output> projectedOutputs = projected.outputs();
    if (rawOutputs.size() != projectedOutputs.size()) {
      throw new IllegalArgumentException("raw and projected output counts disagree");
    }
    List<PendingOrderOutput> outputs = new ArrayList<>(rawOutputs.size());
    for (int i = 0; i < rawOutputs.size(); i++) {
      Transaction.Output raw = rawOutputs.get(i);
      LedgerTransactionProjection.Value value = projectedOutputs.get(i).value();
      outputs.add(
          new PendingOrderOutput(
              raw.address(),
              LedgerValueAdapter.multiAsset(value),
              value.lovelace(),
              Optional.ofNullable(raw.datum() == null ? null : raw.datum().inline())));
    }
    return List.copyOf(outputs);
  }

  private void reconcileConsumed(String network, Transaction tx, long observedAtUnixNanos) {
    for (Transaction.Input input : tx.inputs()) {
      String key = network + ":" + PendingOrders.key(input.txId(), input.index());
      PendingDexOrder filled;
      synchronized (pending) {
        consumed.put(key, observedAtUnixNanos);
        filled = pending.remove(key);
      }
      if (filled != null) {
        post(network, PendingOrderEventJson.event(network, filled, "filled", observedAtUnixNanos));
      }
    }
  }

  private Optional<HttpRequest> fetchRequest(String rawObjectKey) {
    return keySuffix(rawObjectKey)
        .map(
            suffix ->
                HttpRequest.newBuilder(URI.create(coordinatorUrl + "/v1/bodies/" + suffix))
                    .timeout(Duration.ofSeconds(20))
                    .GET()
                    .build());
  }

  private void post(String network, String body) {
    try {
      URI uri =
          URI.create(
              chainhubUrl
                  + "/v1/stream/pending-order?network="
                  + URLEncoder.encode(network == null ? "" : network, StandardCharsets.UTF_8));
      HttpRequest req =
          HttpRequest.newBuilder(uri)
              .timeout(Duration.ofSeconds(5))
              .header("Authorization", "Bearer " + bearer)
              .header("Content-Type", "application/json")
              .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
              .build();
      http.sendAsync(req, HttpResponse.BodyHandlers.discarding()).exceptionally(t -> null);
    } catch (RuntimeException ignored) {
      // Best-effort: never disturb ingest.
    }
  }

  static Optional<String> keySuffix(String rawObjectKey) {
    return BodyKeys.publicSuffixForStoreKey(rawObjectKey);
  }

  private static String trimSlash(String s) {
    return Optional.ofNullable(s).orElse("").replaceAll("/+$", "");
  }

  private static Function<String, DexOrderRegistry> registryFactory(
      MinswapV2PoolPairResolver minswapV2PoolPairResolver) {
    Objects.requireNonNull(minswapV2PoolPairResolver, "minswapV2PoolPairResolver");
    return network -> DexOrderRegistry.forNetwork(network, minswapV2PoolPairResolver);
  }

  private static AutoCloseable closeable(MinswapV2PoolPairResolver minswapV2PoolPairResolver) {
    return minswapV2PoolPairResolver instanceof AutoCloseable closeable ? closeable : null;
  }

  @Override
  public void flush() {
    // Latency-only async pushes; durable truth is the local event feed and object store.
  }

  @Override
  public void close() {
    try {
      http.close();
    } catch (RuntimeException ignored) {
      // shutting down
    }
    if (registryCloseable != null) {
      try {
        registryCloseable.close();
      } catch (Exception ignored) {
        // shutting down
      }
    }
  }
}
