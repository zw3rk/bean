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

import com.zw3rk.bean.index.dex.MinswapV2PoolPair;
import com.zw3rk.bean.index.dex.MinswapV2PoolPairContext;
import com.zw3rk.bean.index.dex.MinswapV2PoolPairResolver;
import com.zw3rk.bean.index.http.JsonParser;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Cache-backed Minswap V2 LP-asset resolver for the sentry pending-order path.
 *
 * <p>The only HTTP operation is {@link #refreshNow()} (or the scheduled loop started by {@link
 * #start()}). {@link #resolve(AssetId)} reads an immutable in-memory snapshot and fails closed:
 * missing, duplicate, stale, and malformed/unrefreshed state never returns current context, so V2
 * orders remain visible without guessed asset labels.
 */
public final class CachedMinswapV2PoolPairResolver
    implements MinswapV2PoolPairResolver, AutoCloseable {

  private static final HexFormat HEX = HexFormat.of();

  private final HttpClient http;
  private final URI snapshotUri;
  private final Duration requestTimeout;
  private final Duration refreshInterval;
  private final Duration staleAfter;
  private final Clock clock;
  private final AtomicReference<Snapshot> snapshot =
      new AtomicReference<>(new Snapshot(Map.of(), Instant.EPOCH, false, null));
  private ScheduledExecutorService scheduler;

  public CachedMinswapV2PoolPairResolver(
      String snapshotUrl, Duration refreshInterval, Duration staleAfter) {
    this(
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
        URI.create(Objects.requireNonNull(snapshotUrl, "snapshotUrl")),
        Duration.ofSeconds(10),
        refreshInterval,
        staleAfter,
        Clock.systemUTC());
  }

  CachedMinswapV2PoolPairResolver(
      HttpClient http,
      URI snapshotUri,
      Duration requestTimeout,
      Duration refreshInterval,
      Duration staleAfter,
      Clock clock) {
    this.http = Objects.requireNonNull(http, "http");
    this.snapshotUri = Objects.requireNonNull(snapshotUri, "snapshotUri");
    this.requestTimeout = positive(requestTimeout, "requestTimeout");
    this.refreshInterval = positive(refreshInterval, "refreshInterval");
    this.staleAfter = positive(staleAfter, "staleAfter");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /** Start the out-of-band refresh loop. Safe to call more than once. */
  public synchronized void start() {
    if (scheduler != null) {
      return;
    }
    scheduler =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              Thread t = new Thread(r, "minswap-v2-pool-pair-cache");
              t.setDaemon(true);
              return t;
            });
    scheduler.scheduleWithFixedDelay(
        this::refreshSafely, 0, refreshInterval.toMillis(), TimeUnit.MILLISECONDS);
  }

  /**
   * Refresh the cache from bean-index now.
   *
   * @return {@code true} when the response was parsed and installed; {@code false} otherwise.
   */
  boolean refreshNow() {
    try {
      HttpRequest request =
          HttpRequest.newBuilder(snapshotUri)
              .timeout(requestTimeout)
              .header("Accept", "application/json")
              .GET()
              .build();
      HttpResponse<String> response =
          http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      if (response.statusCode() != 200) {
        failClosed();
        return false;
      }
      snapshot.set(parseSnapshot(response.body(), clock.instant()));
      return true;
    } catch (IOException e) {
      failClosed();
      return false;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      failClosed();
      return false;
    } catch (RuntimeException e) {
      failClosed();
      return false;
    }
  }

  @Override
  public MinswapV2PoolPairContext resolve(AssetId lpAsset) {
    try {
      if (lpAsset == null) {
        return MinswapV2PoolPairContext.missing();
      }
      Snapshot current = snapshot.get();
      Entry entry = current.byLpAsset().get(assetId(lpAsset));
      if (entry == null) {
        return MinswapV2PoolPairContext.missing();
      }
      if (entry.ambiguous()) {
        return MinswapV2PoolPairContext.ambiguous();
      }
      MinswapV2PoolPair pair = entry.pair().orElse(null);
      if (pair == null) {
        return MinswapV2PoolPairContext.missing();
      }
      if (isStale(current)) {
        return MinswapV2PoolPairContext.stale(pair);
      }
      return MinswapV2PoolPairContext.current(pair);
    } catch (RuntimeException e) {
      return MinswapV2PoolPairContext.missing();
    }
  }

  @Override
  public synchronized void close() {
    if (scheduler != null) {
      scheduler.shutdownNow();
      scheduler = null;
    }
    try {
      http.close();
    } catch (RuntimeException ignored) {
      // Best-effort teardown.
    }
  }

  private void refreshSafely() {
    refreshNow();
  }

  private void failClosed() {
    snapshot.updateAndGet(s -> new Snapshot(s.byLpAsset(), s.refreshedAt(), false, s.tip()));
  }

  private boolean isStale(Snapshot current) {
    if (!current.trusted()) {
      return true;
    }
    if (current.refreshedAt().equals(Instant.EPOCH)) {
      return true;
    }
    return !clock.instant().isBefore(current.refreshedAt().plus(staleAfter));
  }

  private static Snapshot parseSnapshot(String json, Instant refreshedAt) {
    if (!(JsonParser.parse(json) instanceof Map<?, ?> root)) {
      throw new IllegalArgumentException("Minswap V2 pool-pairs snapshot must be a JSON object");
    }
    Object pairsValue = root.get("pairs");
    if (!(pairsValue instanceof List<?> pairs)) {
      throw new IllegalArgumentException("Minswap V2 pool-pairs snapshot requires pairs array");
    }
    Tip tip = parseTip(root.get("tip"));
    Object pairCountValue = root.get("pair_count");
    if (pairCountValue != null) {
      if (!(pairCountValue instanceof Number n) || n.longValue() != pairs.size()) {
        throw new IllegalArgumentException("Minswap V2 pool-pairs pair_count mismatch");
      }
    }

    Map<String, Entry> byLp = new LinkedHashMap<>();
    Map<String, Integer> seen = new HashMap<>();
    for (Object pairValue : pairs) {
      MinswapV2PoolPair pair = parsePair(pairValue);
      String lpAsset = assetId(pair.lpAsset());
      int count = seen.merge(lpAsset, 1, Integer::sum);
      byLp.put(lpAsset, count > 1 ? Entry.duplicate() : Entry.current(pair));
    }
    return new Snapshot(Map.copyOf(byLp), refreshedAt, true, tip);
  }

  private static Tip parseTip(Object value) {
    if (!(value instanceof Map<?, ?> tip)) {
      throw new IllegalArgumentException("Minswap V2 pool-pairs snapshot requires tip object");
    }
    Object slotValue = tip.get("slot");
    if (!(slotValue instanceof Number slotNumber) || slotNumber.longValue() < 0) {
      throw new IllegalArgumentException("Minswap V2 pool-pairs tip requires non-negative slot");
    }
    String hashHex = string(tip, "hash");
    byte[] hash = HEX.parseHex(hashHex);
    if (hash.length != 32) {
      throw new IllegalArgumentException("Minswap V2 pool-pairs tip hash must be 32 bytes");
    }
    return new Tip(slotNumber.longValue(), hashHex);
  }

  private static MinswapV2PoolPair parsePair(Object value) {
    if (!(value instanceof Map<?, ?> pair)) {
      throw new IllegalArgumentException("Minswap V2 pool pair must be a JSON object");
    }
    String lpAsset = string(pair, "lp_asset");
    String poolId = string(pair, "pool_id");
    AssetId lp = asset(lpAsset);
    if (!HEX.formatHex(lp.assetName()).equals(poolId)) {
      throw new IllegalArgumentException("Minswap V2 pool_id must match LP asset name");
    }
    return new MinswapV2PoolPair(
        poolId, lp, parseAsset(pair.get("asset_a")), parseAsset(pair.get("asset_b")));
  }

  private static Optional<AssetId> parseAsset(Object value) {
    if (value instanceof String s) {
      return parseAssetString(s);
    }
    if (value instanceof Map<?, ?> m) {
      if (Boolean.TRUE.equals(m.get("ada"))) {
        return Optional.empty();
      }
      Object assetId = m.get("asset_id");
      if (assetId instanceof String s && !s.isBlank()) {
        return parseAssetString(s);
      }
      return Optional.of(asset(string(m, "policy_id"), string(m, "asset_name")));
    }
    throw new IllegalArgumentException("asset side must be an object or asset-id string");
  }

  private static Optional<AssetId> parseAssetString(String value) {
    String s = value.trim();
    if (s.equals("lovelace")) {
      return Optional.empty();
    }
    return Optional.of(asset(s));
  }

  private static AssetId asset(String value) {
    int dot = value.indexOf('.');
    if (dot < 0) {
      throw new IllegalArgumentException("asset id must be policy.asset_name");
    }
    return asset(value.substring(0, dot), value.substring(dot + 1));
  }

  private static AssetId asset(String policyId, String assetName) {
    return new AssetId(HEX.parseHex(policyId), HEX.parseHex(assetName));
  }

  private static String assetId(AssetId id) {
    return HEX.formatHex(id.policyId()) + "." + HEX.formatHex(id.assetName());
  }

  private static String string(Map<?, ?> map, String key) {
    Object value = map.get(key);
    if (value instanceof String s && !s.isBlank()) {
      return s.trim();
    }
    throw new IllegalArgumentException("missing string field " + key);
  }

  private static Duration positive(Duration duration, String name) {
    Objects.requireNonNull(duration, name);
    if (duration.isZero() || duration.isNegative() || duration.toMillis() <= 0) {
      throw new IllegalArgumentException(name + " must be positive");
    }
    return duration;
  }

  private record Snapshot(
      Map<String, Entry> byLpAsset, Instant refreshedAt, boolean trusted, Tip tip) {}

  private record Tip(long slot, String hashHex) {}

  private record Entry(Optional<MinswapV2PoolPair> pair, boolean ambiguous) {
    static Entry current(MinswapV2PoolPair pair) {
      return new Entry(Optional.of(pair), false);
    }

    static Entry duplicate() {
      return new Entry(Optional.empty(), true);
    }
  }
}
