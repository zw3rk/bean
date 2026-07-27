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

import com.zw3rk.bean.index.AssetAnalytics;
import com.zw3rk.bean.index.HandleIndex;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.OutputRef;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.index.cnt.Bech32;
import com.zw3rk.bean.index.leios.LeiosIndex;
import com.zw3rk.bean.kalxas.model.AssetId;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * The rich, entity-centric HTTP surface (ADR-0011, Cardanoscan-style presentation) — serves the
 * cross-linked entity graph from {@link EntityApi}: {@code GET /address/{addr}}, {@code
 * /transaction/{txid}}, {@code /asset/{policy.name}}, {@code /policy/{policyId}}, {@code
 * /output/{index@txid}}, {@code /handle/{$name}} (ADA Handle → address). Addresses accept bech32
 * ({@code addr…}/{@code stake…}) or raw hex; assets are {@code policyHex.assetNameHex}; an {@code
 * /address} response also lists the {@code handles} held there. Reads run under the index read lock
 * ({@code index.read(...)}, concurrent with other reads, excluded only by ingest/close). Served via
 * {@link QueryHttpTransport}: Helidon by default (HTTP/1.1 + h2c HTTP/2), the legacy JDK server
 * under {@code --legacy-http}.
 */
public final class RichHttpServer implements AutoCloseable {

  private static final HexFormat HEX = HexFormat.of();
  private static final int MAX_TOKEN_LIMIT = 100;

  private final QueryIndex index;
  private final EntityApi api;
  private final MinswapV2PoolPairApi minswapV2PoolPairApi;
  private final DexApi dexApi;
  private final LedgerEntityApi ledgerApi; // nullable: Tier-2 pool/gov routes (LedgerProjection)
  private final LeiosApi leiosApi; // nullable: optional Leios object store
  private final BooleanSupplier projectionApisReady;
  private QueryHttpTransport transport;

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
    this(index, handleIndex, dexApi, ledger, networkId, epochToFirstSlot, null);
  }

  public RichHttpServer(
      QueryIndex index,
      HandleIndex handleIndex,
      DexApi dexApi,
      LedgerProjection ledger,
      int networkId,
      java.util.function.LongUnaryOperator epochToFirstSlot,
      LeiosIndex leiosIndex) {
    this(index, handleIndex, dexApi, ledger, networkId, epochToFirstSlot, leiosIndex, true);
  }

  public RichHttpServer(
      QueryIndex index,
      HandleIndex handleIndex,
      DexApi dexApi,
      LedgerProjection ledger,
      int networkId,
      java.util.function.LongUnaryOperator epochToFirstSlot,
      LeiosIndex leiosIndex,
      boolean projectionApisReady) {
    this(
        index,
        handleIndex,
        dexApi,
        ledger,
        networkId,
        epochToFirstSlot,
        leiosIndex,
        () -> projectionApisReady);
  }

  public RichHttpServer(
      QueryIndex index,
      HandleIndex handleIndex,
      DexApi dexApi,
      LedgerProjection ledger,
      int networkId,
      java.util.function.LongUnaryOperator epochToFirstSlot,
      LeiosIndex leiosIndex,
      BooleanSupplier projectionApisReady) {
    this.index = Objects.requireNonNull(index, "index");
    this.api = new EntityApi(index, handleIndex, null, networkId, epochToFirstSlot);
    this.minswapV2PoolPairApi = new MinswapV2PoolPairApi(index);
    this.dexApi = dexApi;
    this.ledgerApi = ledger == null ? null : new LedgerEntityApi(ledger);
    this.leiosApi = leiosIndex == null ? null : new LeiosApi(leiosIndex);
    this.projectionApisReady = Objects.requireNonNull(projectionApisReady, "projectionApisReady");
  }

  /** Start on {@code port} (0 = ephemeral) on the default (Helidon) transport; returns the port. */
  public int start(int port) {
    return start(port, null);
  }

  /** Start on {@code bindHost}:{@code port} on the default (Helidon) transport. */
  public int start(int port, String bindHost) {
    return start(port, bindHost, false);
  }

  /** Start on {@code bindHost}:{@code port}; {@code legacy} selects the JDK fallback transport. */
  public int start(int port, String bindHost, boolean legacy) {
    transport = QueryHttpTransport.create(legacy);
    return transport.start(port, bindHost, this::handle, RichHttpServer::error);
  }

  @Override
  public void close() {
    if (transport != null) {
      transport.close();
      transport = null;
    }
  }

  private HttpReply handle(HttpReq req) {
    if (!"GET".equals(req.method())) {
      return HttpReply.json(405, Json.obj().str("error", "method not allowed").build());
    }
    return route(req, req.path());
  }

  /**
   * Uncaught route exception → 503 for a projection API that is not yet ready (degraded/warming),
   * 400 for bad input, else 500 (preserves the JDK-server contract).
   */
  private static HttpReply error(Throwable t) {
    int status;
    if (t instanceof ProjectionNotReady) {
      status = 503;
    } else if (t instanceof IllegalArgumentException) {
      status = 400;
    } else {
      status = 500;
    }
    return HttpReply.json(status, Json.obj().str("error", String.valueOf(t.getMessage())).build());
  }

  private HttpReply route(HttpReq req, String path) {
    if (path.startsWith("/address/")) {
      return HttpReply.json(
          200, readIndex(() -> api.address(addressBytes(segment(path, "/address/")))));
    } else if (path.startsWith("/transaction/")) {
      byte[] txId = HEX.parseHex(segment(path, "/transaction/"));
      return respondOrNotFound(readIndex(() -> api.transaction(txId)), "transaction");
    } else if (path.startsWith("/asset/")) {
      String rest = segment(path, "/asset/");
      if (rest.endsWith("/history")) {
        return HttpReply.json(
            200,
            readIndex(
                () ->
                    api.assetHistory(
                        asset(rest.substring(0, rest.length() - "/history".length())))));
      } else {
        return HttpReply.json(200, readIndex(() -> api.asset(asset(rest))));
      }
    } else if (path.startsWith("/policy/")) {
      String rest = segment(path, "/policy/");
      if (rest.endsWith("/mints")) {
        return HttpReply.json(
            200,
            readIndex(
                () ->
                    api.policyMints(
                        HEX.parseHex(rest.substring(0, rest.length() - "/mints".length())))));
      } else {
        return HttpReply.json(200, readIndex(() -> api.policy(HEX.parseHex(rest))));
      }
    } else if (path.startsWith("/output/")) {
      return respondOrNotFound(
          readIndex(() -> api.output(outputRef(segment(path, "/output/")))), "output");
    } else if (path.startsWith("/handle/")) {
      String name = segment(path, "/handle/");
      Optional<Long> atSlot = atSlot(req);
      return respondOrNotFound(
          readIndex(
              () -> {
                if (atSlot.isPresent()) {
                  requireProjectionApisReady("historical handle projection");
                  return api.handleAt(name, atSlot.get());
                }
                return api.handle(name);
              }),
          "handle");
    } else if ("/cnt/tokens".equals(path) || "/tokens".equals(path)) {
      return HttpReply.json(200, readIndex(() -> api.tokens(tokenRanking(req), tokenLimit(req))));
    } else if ("/dex/pools".equals(path)) {
      return HttpReply.json(200, readIndex(() -> requireDex().pools()));
    } else if ("/dex/minswap-v2/pool-pairs".equals(path)) {
      return HttpReply.json(200, readIndex(minswapV2PoolPairApi::snapshot));
    } else if (path.startsWith("/dex/minswap-v2/pool-pair/")) {
      return HttpReply.json(
          200,
          readIndex(
              () ->
                  minswapV2PoolPairApi.resolve(
                      asset(segment(path, "/dex/minswap-v2/pool-pair/")))));
    } else if (path.startsWith("/dex/pool/")) {
      return respondOrNotFound(
          readIndex(() -> requireDex().pool(segment(path, "/dex/pool/"))), "pool");
    } else if ("/dex/pairs".equals(path)) {
      return HttpReply.json(200, readIndex(() -> requireDex().pairs()));
    } else if ("/dex/volume".equals(path)) {
      return HttpReply.json(200, readIndex(() -> requireDex().volumes()));
    } else if (path.startsWith("/dex/trades/")) {
      return HttpReply.json(
          200, readIndex(() -> requireDex().pairTrades(segment(path, "/dex/trades/"))));
    } else if (path.startsWith("/dex/ohlc/")) {
      return HttpReply.json(
          200,
          readIndex(
              () ->
                  requireDex()
                      .ohlc(
                          segment(path, "/dex/ohlc/"), longQuery(req, "interval_slots", 3_600L))));
    } else if ("/tx/metalabels".equals(path)) {
      return HttpReply.json(200, readIndex(api::txMetalabels));
    } else if (path.startsWith("/tx/by-metalabel/")) {
      return HttpReply.json(
          200,
          readIndex(() -> api.txByMetalabel(Long.parseLong(segment(path, "/tx/by-metalabel/")))));
    } else if ("/addresses".equals(path)) {
      Page p =
          Page.parse(queryParam(req, "limit").orElse(null), queryParam(req, "after").orElse(null));
      return HttpReply.json(200, readIndex(() -> api.addressList(p.after(), p.limit())));
    } else if ("/accounts".equals(path)) {
      Page p =
          Page.parse(queryParam(req, "limit").orElse(null), queryParam(req, "after").orElse(null));
      return HttpReply.json(200, readIndex(() -> api.accountList(p.after(), p.limit())));
    } else if (path.startsWith("/account/") && path.endsWith("/updates")) {
      String seg = segment(path, "/account/");
      return HttpReply.json(
          200,
          readIndex(
              () ->
                  api.accountUpdates(
                      stakeCred(seg.substring(0, seg.length() - "/updates".length())))));
    } else if (path.startsWith("/epoch/") && path.endsWith("/tx-outs")) {
      long epoch = epochOf(path, "/tx-outs");
      Page p =
          Page.parse(queryParam(req, "limit").orElse(null), queryParam(req, "after").orElse(null));
      return HttpReply.json(200, readIndex(() -> api.txOutsEpoch(epoch, p.after(), p.limit())));
    } else if (path.startsWith("/epoch/") && path.endsWith("/block-protocols")) {
      return HttpReply.json(
          200, readIndex(() -> api.epochBlockProtocols(epochOf(path, "/block-protocols"))));
    } else if ("/pools".equals(path)) {
      return HttpReply.json(200, requireLedger().pools());
    } else if ("/pools/retired".equals(path)) {
      return HttpReply.json(200, requireLedger().poolRetirements());
    } else if (path.startsWith("/pool/")) {
      return routePool(segment(path, "/pool/"));
    } else if ("/gov/proposals".equals(path)) {
      return HttpReply.json(200, requireLedger().govProposals());
    } else if ("/gov/votes".equals(path)) {
      return HttpReply.json(200, requireLedger().govVotes());
    } else if ("/gov/dreps".equals(path)) {
      return HttpReply.json(200, requireLedger().dreps());
    } else if (path.startsWith("/gov/dreps/")) {
      return routeDrep(segment(path, "/gov/dreps/"));
    } else if ("/gov/committee/votes".equals(path)) {
      return HttpReply.json(200, requireLedger().committeeVotes());
    } else if (path.startsWith("/gov/pool-votes/")) {
      return respondOrNotFound(
          requireLedger().poolVotes(poolIdBytes(segment(path, "/gov/pool-votes/"))), "pool");
    } else if ("/leios".equals(path)
        || "/leios/status".equals(path)
        || path.startsWith("/leios/")) {
      return routeLeios(req, path);
    } else {
      return HttpReply.json(404, Json.obj().str("error", "not found").build());
    }
  }

  /**
   * Sub-route the {@code /gov/dreps/{idHex}[/votes]} family (one hex path param, optional suffix).
   */
  private HttpReply routeDrep(String rest) {
    if (rest.endsWith("/votes")) {
      byte[] id = HEX.parseHex(rest.substring(0, rest.length() - "/votes".length()));
      return respondOrNotFound(requireLedger().drepVotes(id), "drep");
    } else {
      return respondOrNotFound(requireLedger().drep(HEX.parseHex(rest)), "drep");
    }
  }

  /**
   * Sub-route the {@code /pool/{id}[/delegators|/updates]} family (one path param, optional
   * suffix).
   */
  private HttpReply routePool(String rest) {
    if (rest.endsWith("/delegators")) {
      byte[] id = poolIdBytes(rest.substring(0, rest.length() - "/delegators".length()));
      return respondOrNotFound(requireLedger().poolDelegators(id), "pool");
    } else if (rest.endsWith("/updates")) {
      byte[] id = poolIdBytes(rest.substring(0, rest.length() - "/updates".length()));
      return respondOrNotFound(requireLedger().poolUpdates(id), "pool");
    } else {
      return respondOrNotFound(requireLedger().pool(poolIdBytes(rest)), "pool");
    }
  }

  private HttpReply routeLeios(HttpReq req, String path) {
    if (leiosApi == null) {
      return HttpReply.json(404, Json.obj().str("error", "leios API is not enabled").build());
    }
    if ("/leios/status".equals(path)) {
      return HttpReply.json(200, leiosApi.status());
    } else if ("/leios/ebs".equals(path)) {
      Optional<Long> slot = nonNegativeLongQuery(req, "slot");
      if (slot.isPresent()) {
        return HttpReply.json(200, leiosApi.endorserBlocksAtSlot(slot.get()));
      }
      SlotRange range = leiosRange(req);
      return HttpReply.json(200, leiosApi.endorserBlocksInRange(range.from(), range.to()));
    } else if (path.startsWith("/leios/eb/")) {
      return routeLeiosEb(segment(path, "/leios/eb/"));
    } else if ("/leios/voters".equals(path)) {
      SlotRange range = leiosRange(req);
      return HttpReply.json(200, leiosApi.voterParticipation(range.from(), range.to()));
    } else if ("/leios/rb-certs".equals(path)) {
      SlotRange range = leiosRange(req);
      return HttpReply.json(200, leiosApi.onchainCerts(range.from(), range.to()));
    } else {
      return HttpReply.json(404, Json.obj().str("error", "leios route not found").build());
    }
  }

  private SlotRange leiosRange(HttpReq req) {
    long from = nonNegativeLongQuery(req, "from", 0);
    long to = nonNegativeLongQuery(req, "to", leiosApi.highWaterSlot());
    if (from > to) {
      throw new IllegalArgumentException("from must be <= to");
    }
    return new SlotRange(from, to);
  }

  private HttpReply routeLeiosEb(String rest) {
    if (rest.endsWith("/votes")) {
      byte[] ebHash = HEX.parseHex(rest.substring(0, rest.length() - "/votes".length()));
      return HttpReply.json(200, leiosApi.votes(ebHash));
    } else if (rest.endsWith("/tx-refs")) {
      byte[] ebHash = HEX.parseHex(rest.substring(0, rest.length() - "/tx-refs".length()));
      return respondOrNotFound(leiosApi.ebTxRefs(ebHash), "endorser block tx refs");
    } else {
      return respondOrNotFound(leiosApi.endorserBlock(HEX.parseHex(rest)), "endorser block");
    }
  }

  private DexApi requireDex() {
    requireProjectionApisReady("DEX projection");
    if (dexApi == null) {
      throw new IllegalArgumentException("dex API is not enabled");
    }
    return dexApi;
  }

  private LedgerEntityApi requireLedger() {
    requireProjectionApisReady("ledger projection");
    if (ledgerApi == null) {
      throw new IllegalArgumentException("ledger projection is not enabled");
    }
    return ledgerApi;
  }

  private void requireProjectionApisReady(String surface) {
    if (!projectionApisReady.getAsBoolean()) {
      throw new ProjectionNotReady(
          surface + " is warming; projection bundle is missing or still being repaired");
    }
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
  private static Optional<Long> atSlot(HttpReq req) {
    return longQuery(req, "at_slot");
  }

  private static AssetAnalytics.Ranking tokenRanking(HttpReq req) {
    return queryParam(req, "ranking")
        .map(s -> s.trim().toUpperCase().replace('-', '_'))
        .map(AssetAnalytics.Ranking::valueOf)
        .orElse(AssetAnalytics.Ranking.TOP_SUPPLY);
  }

  private static int intQuery(HttpReq req, String name, int defaultValue) {
    return queryParam(req, name).map(Integer::parseInt).orElse(defaultValue);
  }

  private static int tokenLimit(HttpReq req) {
    int limit = intQuery(req, "limit", 50);
    if (limit < 0) {
      throw new IllegalArgumentException("limit must be >= 0");
    }
    return Math.min(limit, MAX_TOKEN_LIMIT);
  }

  private static long longQuery(HttpReq req, String name, long defaultValue) {
    return longQuery(req, name).orElse(defaultValue);
  }

  private static Optional<Long> longQuery(HttpReq req, String name) {
    return queryParam(req, name).map(Long::parseLong);
  }

  /** A query parameter with a non-empty value (an empty value is treated as absent, as before). */
  private static Optional<String> queryParam(HttpReq req, String name) {
    return req.q(name).filter(v -> !v.isEmpty());
  }

  private static long nonNegativeLongQuery(HttpReq req, String name, long defaultValue) {
    return nonNegativeLongQuery(req, name).orElse(defaultValue);
  }

  private static Optional<Long> nonNegativeLongQuery(HttpReq req, String name) {
    Optional<Long> value = longQuery(req, name);
    if (value.isPresent() && value.orElseThrow() < 0) {
      throw new IllegalArgumentException(name + " must be >= 0");
    }
    return value;
  }

  private static HttpReply respondOrNotFound(Optional<String> body, String kind) {
    return body.isPresent()
        ? HttpReply.json(200, body.get())
        : HttpReply.json(404, Json.obj().str("error", kind + " not found").build());
  }

  private record SlotRange(long from, long to) {}

  private static final class ProjectionNotReady extends RuntimeException {
    ProjectionNotReady(String message) {
      super(message);
    }
  }
}
