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
package com.zw3rk.bean.index.utxorpc;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zw3rk.bean.index.BlockStore;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.Pattern;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.index.http.HttpServerRuntime;
import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.index.http.JsonParser;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;

/**
 * A UtxoRPC (U5C) surface over the <b>Connect protocol</b> on HTTP POST, with both transports
 * Connect offers: <b>JSON</b> (default) and <b>binary protobuf</b> ({@code Content-Type:
 * application/proto}, {@link U5cProto}) — the latter is the binary wire parity real U5C clients
 * use, achieved without a protoc/grpc-java codegen toolchain (which the offline build cannot fetch)
 * by hand-encoding the small messages against the canonical {@code utxorpc/spec} field numbers.
 * Routes are the fully-qualified RPC paths: {@code POST
 * /utxorpc.v1alpha.query.QueryService/{ReadUtxos, SearchUtxos,ReadData}} and {@code
 * /utxorpc.v1alpha.sync.SyncService/{ReadTip,FetchBlock, DumpHistory}}. In JSON, {@code bytes} are
 * base64 and 64-bit ints are strings (proto-JSON).
 */
public final class UtxoRpcServer implements AutoCloseable {

  private static final String QUERY = "/utxorpc.v1alpha.query.QueryService/";
  private static final String SYNC = "/utxorpc.v1alpha.sync.SyncService/";
  private static final Base64.Encoder B64E = Base64.getEncoder();
  private static final Base64.Decoder B64D = Base64.getDecoder();

  private final UtxoRpcService service;
  private HttpServer server;
  private ExecutorService executor;

  public UtxoRpcServer(QueryIndex index) {
    this(index, null);
  }

  /**
   * With a {@link BlockStore} wired, the sync RPCs ({@code FetchBlock}/{@code DumpHistory}) serve
   * whole blocks.
   */
  public UtxoRpcServer(QueryIndex index, BlockStore blockStore) {
    Objects.requireNonNull(index, "index");
    this.service =
        blockStore == null ? new UtxoRpcService(index) : new UtxoRpcService(index, blockStore);
  }

  public int start(int port) throws IOException {
    return start(port, null);
  }

  public int start(int port, String bindHost) throws IOException {
    server = HttpServer.create(address(port, bindHost), 0);
    executor = HttpServerRuntime.newExecutor();
    server.setExecutor(executor);
    server.createContext("/", this::handle);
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

  private void handle(HttpExchange ex) throws IOException {
    String contentType = ex.getRequestHeaders().getFirst("Content-Type");
    if (contentType != null && contentType.contains("application/proto")) {
      handleBinary(ex);
      return;
    }
    try {
      String path = ex.getRequestURI().getPath();
      String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
      Map<String, Object> req = body.isBlank() ? Map.of() : asMap(JsonParser.parse(body));
      String result =
          switch (path) {
            case QUERY + "ReadUtxos" -> readUtxos(req);
            case QUERY + "SearchUtxos" -> searchUtxos(req);
            case QUERY + "ReadData" -> readData(req);
            case SYNC + "ReadTip" -> readTip();
            default -> null;
          };
      if (result == null) {
        respond(ex, 404, Json.obj().str("code", "not_found").str("message", path).build());
      } else {
        respond(ex, 200, result);
      }
    } catch (RuntimeException bad) {
      respond(
          ex,
          400,
          Json.obj()
              .str("code", "invalid_argument")
              .str("message", String.valueOf(bad.getMessage()))
              .build());
    }
  }

  /**
   * The Connect binary-protobuf transport: same RPCs as JSON, encoded over the {@link U5cProto}
   * wire.
   */
  private void handleBinary(HttpExchange ex) throws IOException {
    try {
      String path = ex.getRequestURI().getPath();
      byte[] req = ex.getRequestBody().readAllBytes();
      byte[] result =
          switch (path) {
            case QUERY + "ReadUtxos" ->
                U5cProto.encodeReadUtxosResponse(
                    service.readUtxos(U5cProto.decodeReadUtxosRequest(req)));
            case SYNC + "ReadTip" -> U5cProto.encodeReadTipResponse(service.readTip());
            case SYNC + "FetchBlock" -> U5cProto.encodeBlockListResponse(fetchBlocks(req));
            case SYNC + "DumpHistory" -> U5cProto.encodeBlockListResponse(dumpHistory(req));
            default -> null;
          };
      if (result == null) {
        respondProto(ex, 404, new byte[0]);
      } else {
        respondProto(ex, 200, result);
      }
    } catch (RuntimeException bad) {
      respondProto(ex, 400, new byte[0]);
    }
  }

  private List<byte[]> fetchBlocks(byte[] req) {
    List<byte[]> blocks = new ArrayList<>();
    for (byte[] hash : U5cProto.decodeFetchBlockHashes(req)) {
      service.fetchBlock(hash).ifPresent(blocks::add);
    }
    return blocks;
  }

  private List<byte[]> dumpHistory(byte[] req) {
    long[] cursor = U5cProto.decodeDumpHistoryRequest(req); // [startHeight, maxItems]
    int max = cursor[1] <= 0 ? 100 : (int) Math.min(cursor[1], 1000);
    return service.dumpHistory(cursor[0], max);
  }

  private String readUtxos(Map<String, Object> req) {
    List<U5cTxoRef> refs = new ArrayList<>();
    for (Object k : asList(req.get("keys"))) {
      Map<String, Object> ref = asMap(k);
      refs.add(
          new U5cTxoRef(
              B64D.decode((String) ref.get("hash")), ((Number) ref.get("index")).longValue()));
    }
    return items(service.readUtxos(refs));
  }

  private String searchUtxos(Map<String, Object> req) {
    return items(
        service.searchUtxos(
            predicate(asMap(req.get("predicate"))), Boolean.TRUE.equals(req.get("allowFullScan"))));
  }

  private String readData(Map<String, Object> req) {
    Json.Arr items = Json.arr();
    for (Object k : asList(req.get("keys"))) {
      byte[] hash = B64D.decode((String) k);
      service
          .readData(hash)
          .ifPresent(
              data ->
                  items.raw(
                      Json.obj()
                          .str("hash", B64E.encodeToString(hash))
                          .str("data", B64E.encodeToString(data))
                          .build()));
    }
    return Json.obj().raw("items", items.build()).build();
  }

  private String readTip() {
    return service
        .readTip()
        .map(
            t ->
                Json.obj()
                    .raw(
                        "tip",
                        Json.obj()
                            .num("slot", t.slot())
                            .str("hash", B64E.encodeToString(t.hash()))
                            .build())
                    .build())
        .orElse(Json.obj().nul("tip").build());
  }

  private static Pattern predicate(Map<String, Object> predicate) {
    if (predicate.get("address") instanceof String a) {
      return new Pattern.Address(B64D.decode(a));
    }
    if (predicate.get("asset") instanceof Map<?, ?> asset) {
      @SuppressWarnings("unchecked")
      Map<String, Object> m = (Map<String, Object>) asset;
      byte[] name = m.get("name") instanceof String s ? B64D.decode(s) : null;
      return new Pattern.Asset(B64D.decode((String) m.get("policyId")), name);
    }
    if (predicate.get("policyId") instanceof String p) {
      return new Pattern.Asset(B64D.decode(p), null);
    }
    return Pattern.any();
  }

  private static String items(List<Match> matches) {
    Json.Arr arr = Json.arr();
    for (Match m : matches) {
      arr.raw(utxo(m));
    }
    return Json.obj().raw("items", arr.build()).build();
  }

  private static String utxo(Match m) {
    Json.Obj txoRef =
        Json.obj().str("hash", B64E.encodeToString(m.ref().txId())).num("index", m.ref().index());
    return Json.obj().raw("txoRef", txoRef.build()).raw("cardano", cardanoOutput(m)).build();
  }

  private static String cardanoOutput(Match m) {
    Json.Obj o =
        Json.obj()
            .str("address", B64E.encodeToString(m.address()))
            .str("coin", Long.toString(m.coin()));

    Map<String, List<Map.Entry<AssetId, BigInteger>>> byPolicy = new LinkedHashMap<>();
    for (Map.Entry<AssetId, BigInteger> e : m.assets().quantities().entrySet()) {
      byPolicy
          .computeIfAbsent(B64E.encodeToString(e.getKey().policyId()), p -> new ArrayList<>())
          .add(e);
    }
    Json.Arr multiasset = Json.arr();
    byPolicy.forEach(
        (policyB64, entries) -> {
          Json.Arr assets = Json.arr();
          for (Map.Entry<AssetId, BigInteger> e : entries) {
            assets.raw(
                Json.obj()
                    .str("name", B64E.encodeToString(e.getKey().assetName()))
                    .str("outputCoin", e.getValue().toString())
                    .build());
          }
          multiasset.raw(
              Json.obj().str("policyId", policyB64).raw("assets", assets.build()).build());
        });
    o.raw("assets", multiasset.build());
    if (m.datum().kind() != Match.DatumRef.Kind.NONE) {
      o.str("datumHash", B64E.encodeToString(m.datum().hash()));
    }
    return o.build();
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> asMap(Object o) {
    return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
  }

  private static List<Object> asList(Object o) {
    return o instanceof List<?> l ? List.copyOf(l) : List.of();
  }

  private static void respond(HttpExchange ex, int status, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    ex.getResponseHeaders().set("Content-Type", "application/json");
    ex.sendResponseHeaders(status, bytes.length);
    try (OutputStream os = ex.getResponseBody()) {
      os.write(bytes);
    }
  }

  private static void respondProto(HttpExchange ex, int status, byte[] body) throws IOException {
    ex.getResponseHeaders().set("Content-Type", "application/proto");
    ex.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
    try (OutputStream os = ex.getResponseBody()) {
      os.write(body);
    }
  }
}
