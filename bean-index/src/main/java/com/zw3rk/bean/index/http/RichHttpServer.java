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
package com.zw3rk.bean.index.http;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zw3rk.bean.index.AssetAnalytics;
import com.zw3rk.bean.index.HandleIndex;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.OutputRef;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.index.cnt.Bech32;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.function.Supplier;

/**
 * The rich, entity-centric HTTP surface (ADR-0011, Cardanoscan-style presentation) — serves the
 * cross-linked entity graph from {@link EntityApi}: {@code GET /address/{addr}}, {@code
 * /transaction/{txid}}, {@code /asset/{policy.name}}, {@code /policy/{policyId}}, {@code
 * /output/{index@txid}}, {@code /handle/{$name}} (ADA Handle → address). Addresses accept bech32
 * ({@code addr…}/{@code stake…}) or raw hex; assets are {@code policyHex.assetNameHex}; an {@code
 * /address} response also lists the {@code handles} held there. Reads run under the index read lock
 * ({@code index.read(...)}, concurrent with other reads, excluded only by ingest/close). Backed by
 * the JDK HTTP server (no web dependency).
 */
public final class RichHttpServer implements AutoCloseable {

  private static final HexFormat HEX = HexFormat.of();
  private static final int MAX_TOKEN_LIMIT = 100;

  private final QueryIndex index;
  private final EntityApi api;
  private final MinswapV2PoolPairApi minswapV2PoolPairApi;
  private final DexApi dexApi;
  private final LedgerEntityApi ledgerApi; // nullable: Tier-2 pool/gov routes (LedgerProjection)
  private HttpServer server;
  private ExecutorService executor;

  public RichHttpServer(QueryIndex index) {
    this(index, null, null, null);
  }

  public RichHttpServer(QueryIndex index, HandleIndex handleIndex) {
    this(index, handleIndex, null, null);
  }

  public RichHttpServer(QueryIndex index, HandleIndex handleIndex, DexApi dexApi) {
    this(index, handleIndex, dexApi, null);
  }

  public RichHttpServer(
      QueryIndex index, HandleIndex handleIndex, DexApi dexApi, LedgerProjection ledger) {
    this(index, handleIndex, dexApi, ledger, 1); // default mainnet network nibble
  }

  public RichHttpServer(
      QueryIndex index,
      HandleIndex handleIndex,
      DexApi dexApi,
      LedgerProjection ledger,
      int networkId) {
    this(index, handleIndex, dexApi, ledger, networkId, null);
  }

  public RichHttpServer(
      QueryIndex index,
      HandleIndex handleIndex,
      DexApi dexApi,
      LedgerProjection ledger,
      int networkId,
      java.util.function.LongUnaryOperator epochToFirstSlot) {
    this.index = Objects.requireNonNull(index, "index");
    this.api = new EntityApi(index, handleIndex, null, networkId, epochToFirstSlot);
    this.minswapV2PoolPairApi = new MinswapV2PoolPairApi(index);
    this.dexApi = dexApi;
    this.ledgerApi = ledger == null ? null : new LedgerEntityApi(ledger);
  }

  public int start(int port) throws IOException {
    return start(port, null);
  }

  public int start(int port, String bindHost) throws IOException {
    server = HttpServer.create(address(port, bindHost), 0);
    executor = HttpServerRuntime.newExecutor();
    server.setExecutor(executor);
    server.createContext("/", this::dispatch);
    server.start();
    return server.getAddress().getPort();
  }

  private static InetSocketAddress address(int port, String bindHost) {
    return bindHost == null || bindHost.isBlank()
        ? new InetSocketAddress(port)
        : new InetSocketAddress(bindHost, port);
  }

  @Override
  public void close() {
    HttpServerRuntime.close(server, executor);
    server = null;
    executor = null;
  }

  private void dispatch(HttpExchange ex) throws IOException {
    try {
      if (!"GET".equals(ex.getRequestMethod())) {
        respond(ex, 405, Json.obj().str("error", "method not allowed").build());
        return;
      }
      String path = ex.getRequestURI().getPath();
      route(ex, path);
    } catch (IllegalArgumentException bad) {
      respond(ex, 400, Json.obj().str("error", String.valueOf(bad.getMessage())).build());
    } catch (RuntimeException err) {
      respond(ex, 500, Json.obj().str("error", String.valueOf(err.getMessage())).build());
    }
  }

  private void route(HttpExchange ex, String path) throws IOException {
    if (path.startsWith("/address/")) {
      respond(ex, 200, readIndex(() -> api.address(addressBytes(segment(path, "/address/")))));
    } else if (path.startsWith("/transaction/")) {
      byte[] txId = HEX.parseHex(segment(path, "/transaction/"));
      respondOrNotFound(ex, readIndex(() -> api.transaction(txId)), "transaction");
    } else if (path.startsWith("/asset/")) {
      String rest = segment(path, "/asset/");
      if (rest.endsWith("/history")) {
        respond(
            ex,
            200,
            readIndex(
                () ->
                    api.assetHistory(
                        asset(rest.substring(0, rest.length() - "/history".length())))));
      } else {
        respond(ex, 200, readIndex(() -> api.asset(asset(rest))));
      }
    } else if (path.startsWith("/policy/")) {
      String rest = segment(path, "/policy/");
      if (rest.endsWith("/mints")) {
        respond(
            ex,
            200,
            readIndex(
                () ->
                    api.policyMints(
                        HEX.parseHex(rest.substring(0, rest.length() - "/mints".length())))));
      } else {
        respond(ex, 200, readIndex(() -> api.policy(HEX.parseHex(rest))));
      }
    } else if (path.startsWith("/output/")) {
      respondOrNotFound(
          ex, readIndex(() -> api.output(outputRef(segment(path, "/output/")))), "output");
    } else if (path.startsWith("/handle/")) {
      String name = segment(path, "/handle/");
      Optional<Long> atSlot = atSlot(ex);
      respondOrNotFound(
          ex,
          readIndex(() -> atSlot.isPresent() ? api.handleAt(name, atSlot.get()) : api.handle(name)),
          "handle");
    } else if ("/cnt/tokens".equals(path) || "/tokens".equals(path)) {
      respond(ex, 200, readIndex(() -> api.tokens(tokenRanking(ex), tokenLimit(ex))));
    } else if ("/dex/pools".equals(path)) {
      respond(ex, 200, readIndex(() -> requireDex().pools()));
    } else if ("/dex/minswap-v2/pool-pairs".equals(path)) {
      respond(ex, 200, readIndex(minswapV2PoolPairApi::snapshot));
    } else if (path.startsWith("/dex/minswap-v2/pool-pair/")) {
      respond(
          ex,
          200,
          readIndex(
              () ->
                  minswapV2PoolPairApi.resolve(
                      asset(segment(path, "/dex/minswap-v2/pool-pair/")))));
    } else if (path.startsWith("/dex/pool/")) {
      respondOrNotFound(
          ex, readIndex(() -> requireDex().pool(segment(path, "/dex/pool/"))), "pool");
    } else if ("/dex/pairs".equals(path)) {
      respond(ex, 200, readIndex(() -> requireDex().pairs()));
    } else if ("/dex/volume".equals(path)) {
      respond(ex, 200, readIndex(() -> requireDex().volumes()));
    } else if (path.startsWith("/dex/trades/")) {
      respond(ex, 200, readIndex(() -> requireDex().pairTrades(segment(path, "/dex/trades/"))));
    } else if (path.startsWith("/dex/ohlc/")) {
      respond(
          ex,
          200,
          readIndex(
              () ->
                  requireDex()
                      .ohlc(segment(path, "/dex/ohlc/"), longQuery(ex, "interval_slots", 3_600L))));
    } else if ("/tx/metalabels".equals(path)) {
      respond(ex, 200, readIndex(api::txMetalabels));
    } else if (path.startsWith("/tx/by-metalabel/")) {
      respond(
          ex,
          200,
          readIndex(() -> api.txByMetalabel(Long.parseLong(segment(path, "/tx/by-metalabel/")))));
    } else if ("/addresses".equals(path)) {
      Page p =
          Page.parse(queryParam(ex, "limit").orElse(null), queryParam(ex, "after").orElse(null));
      respond(ex, 200, readIndex(() -> api.addressList(p.after(), p.limit())));
    } else if ("/accounts".equals(path)) {
      Page p =
          Page.parse(queryParam(ex, "limit").orElse(null), queryParam(ex, "after").orElse(null));
      respond(ex, 200, readIndex(() -> api.accountList(p.after(), p.limit())));
    } else if (path.startsWith("/account/") && path.endsWith("/updates")) {
      String seg = segment(path, "/account/");
      respond(
          ex,
          200,
          readIndex(
              () ->
                  api.accountUpdates(
                      stakeCred(seg.substring(0, seg.length() - "/updates".length())))));
    } else if (path.startsWith("/epoch/") && path.endsWith("/tx-outs")) {
      long epoch = epochOf(path, "/tx-outs");
      Page p =
          Page.parse(queryParam(ex, "limit").orElse(null), queryParam(ex, "after").orElse(null));
      respond(ex, 200, readIndex(() -> api.txOutsEpoch(epoch, p.after(), p.limit())));
    } else if (path.startsWith("/epoch/") && path.endsWith("/block-protocols")) {
      respond(ex, 200, readIndex(() -> api.epochBlockProtocols(epochOf(path, "/block-protocols"))));
    } else if ("/pools".equals(path)) {
      respond(ex, 200, requireLedger().pools());
    } else if ("/pools/retired".equals(path)) {
      respond(ex, 200, requireLedger().poolRetirements());
    } else if (path.startsWith("/pool/")) {
      routePool(ex, segment(path, "/pool/"));
    } else if ("/gov/proposals".equals(path)) {
      respond(ex, 200, requireLedger().govProposals());
    } else if ("/gov/votes".equals(path)) {
      respond(ex, 200, requireLedger().govVotes());
    } else if ("/gov/dreps".equals(path)) {
      respond(ex, 200, requireLedger().dreps());
    } else if (path.startsWith("/gov/dreps/")) {
      routeDrep(ex, segment(path, "/gov/dreps/"));
    } else if ("/gov/committee/votes".equals(path)) {
      respond(ex, 200, requireLedger().committeeVotes());
    } else if (path.startsWith("/gov/pool-votes/")) {
      respondOrNotFound(
          ex, requireLedger().poolVotes(poolIdBytes(segment(path, "/gov/pool-votes/"))), "pool");
    } else {
      respond(ex, 404, Json.obj().str("error", "not found").build());
    }
  }

  /**
   * Sub-route the {@code /gov/dreps/{idHex}[/votes]} family (one hex path param, optional suffix).
   */
  private void routeDrep(HttpExchange ex, String rest) throws IOException {
    if (rest.endsWith("/votes")) {
      byte[] id = HEX.parseHex(rest.substring(0, rest.length() - "/votes".length()));
      respondOrNotFound(ex, requireLedger().drepVotes(id), "drep");
    } else {
      respondOrNotFound(ex, requireLedger().drep(HEX.parseHex(rest)), "drep");
    }
  }

  /**
   * Sub-route the {@code /pool/{id}[/delegators|/updates]} family (one path param, optional
   * suffix).
   */
  private void routePool(HttpExchange ex, String rest) throws IOException {
    if (rest.endsWith("/delegators")) {
      byte[] id = poolIdBytes(rest.substring(0, rest.length() - "/delegators".length()));
      respondOrNotFound(ex, requireLedger().poolDelegators(id), "pool");
    } else if (rest.endsWith("/updates")) {
      byte[] id = poolIdBytes(rest.substring(0, rest.length() - "/updates".length()));
      respondOrNotFound(ex, requireLedger().poolUpdates(id), "pool");
    } else {
      respondOrNotFound(ex, requireLedger().pool(poolIdBytes(rest)), "pool");
    }
  }

  private DexApi requireDex() {
    if (dexApi == null) {
      throw new IllegalArgumentException("dex API is not enabled");
    }
    return dexApi;
  }

  private LedgerEntityApi requireLedger() {
    if (ledgerApi == null) {
      throw new IllegalArgumentException("ledger projection is not enabled");
    }
    return ledgerApi;
  }

  private <T> T readIndex(Supplier<T> read) {
    // Shared read lock: concurrent with other reads, excluded only by ingest/close (IndexLock).
    return index.read(read);
  }

  /**
   * A pool-id path segment: CIP-5 bech32 ({@code pool1…}) or raw hex (28-byte operator key hash).
   */
  private static byte[] poolIdBytes(String s) {
    return s.startsWith("pool") ? Bech32.decode(s).data() : HEX.parseHex(s);
  }

  /** Parse the epoch number from a {@code /epoch/{e}<suffix>} path. */
  private static long epochOf(String path, String suffix) {
    String seg = segment(path, "/epoch/"); // "{e}/tx-outs"
    return Long.parseLong(seg.substring(0, seg.length() - suffix.length()));
  }

  /** A stake-account path segment: bech32 reward address ({@code stake…}) or raw 29-byte hex. */
  private static com.zw3rk.bean.ledger.conway.Credential stakeCred(String s) {
    byte[] addr = s.startsWith("stake") ? Bech32.decode(s).data() : HEX.parseHex(s);
    if (addr.length < 29) {
      throw new IllegalArgumentException("not a stake/reward address: " + s);
    }
    byte[] hash = java.util.Arrays.copyOfRange(addr, 1, 29);
    boolean isScript = (addr[0] & 0xF0) == 0xF0; // 0xE_ = key, 0xF_ = script reward address
    return isScript
        ? com.zw3rk.bean.ledger.conway.Credential.scriptHash(hash)
        : com.zw3rk.bean.ledger.conway.Credential.keyHash(hash);
  }

  /** A path address: bech32 ({@code addr…}/{@code stake…}) or raw hex. */
  private static byte[] addressBytes(String s) {
    return (s.startsWith("addr") || s.startsWith("stake"))
        ? Bech32.decode(s).data()
        : HEX.parseHex(s);
  }

  /** An {@code asset} path segment: {@code policyHex.assetNameHex} (Kupo asset form). */
  private static AssetId asset(String s) {
    String[] parts = s.split("\\.", 2);
    byte[] name = parts.length > 1 ? HEX.parseHex(parts[1]) : new byte[0];
    return new AssetId(HEX.parseHex(parts[0]), name);
  }

  /** An {@code output} path segment: {@code output_index@transaction_id}. */
  private static OutputRef outputRef(String s) {
    String[] parts = s.split("@", 2);
    return new OutputRef(HEX.parseHex(parts[1]), Long.parseLong(parts[0]));
  }

  private static String segment(String path, String prefix) {
    return URLDecoder.decode(path.substring(prefix.length()), StandardCharsets.UTF_8);
  }

  /** The {@code at_slot} query parameter, if present — selects historical handle resolution. */
  private static Optional<Long> atSlot(HttpExchange ex) {
    return longQuery(ex, "at_slot");
  }

  private static AssetAnalytics.Ranking tokenRanking(HttpExchange ex) {
    return queryParam(ex, "ranking")
        .map(s -> s.trim().toUpperCase().replace('-', '_'))
        .map(AssetAnalytics.Ranking::valueOf)
        .orElse(AssetAnalytics.Ranking.TOP_SUPPLY);
  }

  private static int intQuery(HttpExchange ex, String name, int defaultValue) {
    return queryParam(ex, name).map(Integer::parseInt).orElse(defaultValue);
  }

  private static int tokenLimit(HttpExchange ex) {
    int limit = intQuery(ex, "limit", 50);
    if (limit < 0) {
      throw new IllegalArgumentException("limit must be >= 0");
    }
    return Math.min(limit, MAX_TOKEN_LIMIT);
  }

  private static long longQuery(HttpExchange ex, String name, long defaultValue) {
    return longQuery(ex, name).orElse(defaultValue);
  }

  private static Optional<Long> longQuery(HttpExchange ex, String name) {
    return queryParam(ex, name).map(Long::parseLong);
  }

  private static Optional<String> queryParam(HttpExchange ex, String name) {
    String query = ex.getRequestURI().getQuery();
    if (query == null) {
      return Optional.empty();
    }
    for (String pair : query.split("&")) {
      int eq = pair.indexOf('=');
      if (eq > 0 && name.equals(pair.substring(0, eq))) {
        return Optional.of(URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
      }
    }
    return Optional.empty();
  }

  private static void respondOrNotFound(HttpExchange ex, Optional<String> body, String kind)
      throws IOException {
    if (body.isPresent()) {
      respond(ex, 200, body.get());
    } else {
      respond(ex, 404, Json.obj().str("error", kind + " not found").build());
    }
  }

  private static void respond(HttpExchange ex, int status, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    ex.getResponseHeaders().set("Content-Type", "application/json");
    ex.sendResponseHeaders(status, bytes.length);
    try (OutputStream os = ex.getResponseBody()) {
      os.write(bytes);
    }
  }
}
