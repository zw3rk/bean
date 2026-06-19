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
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.Pattern;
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
import java.util.Optional;
import java.util.concurrent.Executors;

/**
 * A UtxoRPC (U5C) surface over the <b>Connect protocol</b> (JSON over HTTP POST) — UtxoRPC's
 * Connect/Buf stack is reachable as JSON, so this is a real U5C transport without a protobuf/grpc
 * codegen toolchain (the binary gRPC/HTTP-2 server vendoring the {@code utxorpc.v1alpha} protos
 * serves the identical {@link UtxoRpcService} and is the documented alternative). Routes are the
 * fully-qualified RPC paths: {@code POST /utxorpc.v1alpha.query.QueryService/{ReadUtxos,SearchUtxos,
 * ReadData}} and {@code /utxorpc.v1alpha.sync.SyncService/ReadTip}. Per proto-JSON, {@code bytes}
 * are base64 and 64-bit ints are strings.
 */
public final class UtxoRpcServer implements AutoCloseable {

  private static final String QUERY = "/utxorpc.v1alpha.query.QueryService/";
  private static final String SYNC = "/utxorpc.v1alpha.sync.SyncService/";
  private static final Base64.Encoder B64E = Base64.getEncoder();
  private static final Base64.Decoder B64D = Base64.getDecoder();

  private final UtxoRpcService service;
  private HttpServer server;

  public UtxoRpcServer(InMemoryIndex index) {
    this.service = new UtxoRpcService(Objects.requireNonNull(index, "index"));
  }

  public int start(int port) throws IOException {
    server = HttpServer.create(new InetSocketAddress(port), 0);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.createContext("/", this::handle);
    server.start();
    return server.getAddress().getPort();
  }

  @Override
  public void close() {
    if (server != null) {
      server.stop(0);
    }
  }

  private void handle(HttpExchange ex) throws IOException {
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
      respond(ex, 400, Json.obj().str("code", "invalid_argument").str("message", String.valueOf(bad.getMessage())).build());
    }
  }

  private String readUtxos(Map<String, Object> req) {
    List<U5cTxoRef> refs = new ArrayList<>();
    for (Object k : asList(req.get("keys"))) {
      Map<String, Object> ref = asMap(k);
      refs.add(new U5cTxoRef(B64D.decode((String) ref.get("hash")), ((Number) ref.get("index")).longValue()));
    }
    return items(service.readUtxos(refs));
  }

  private String searchUtxos(Map<String, Object> req) {
    return items(service.searchUtxos(predicate(asMap(req.get("predicate")))));
  }

  private String readData(Map<String, Object> req) {
    Json.Arr items = Json.arr();
    for (Object k : asList(req.get("keys"))) {
      byte[] hash = B64D.decode((String) k);
      service
          .readData(hash)
          .ifPresent(
              data -> items.raw(Json.obj().str("hash", B64E.encodeToString(hash)).str("data", B64E.encodeToString(data)).build()));
    }
    return Json.obj().raw("items", items.build()).build();
  }

  private String readTip() {
    return service
        .readTip()
        .map(t -> Json.obj().raw("tip", Json.obj().num("slot", t.slot()).str("hash", B64E.encodeToString(t.hash())).build()).build())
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
    Json.Obj txoRef = Json.obj().str("hash", B64E.encodeToString(m.ref().txId())).num("index", m.ref().index());
    return Json.obj().raw("txoRef", txoRef.build()).raw("cardano", cardanoOutput(m)).build();
  }

  private static String cardanoOutput(Match m) {
    Json.Obj o = Json.obj().str("address", B64E.encodeToString(m.address())).str("coin", Long.toString(m.coin()));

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
          multiasset.raw(Json.obj().str("policyId", policyB64).raw("assets", assets.build()).build());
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
}
