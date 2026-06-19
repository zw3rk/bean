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
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.cnt.Bech32;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executors;

/**
 * An Ogmios-compatible JSON-RPC 2.0 bridge (ADR-0011) over HTTP POST — Ogmios accepts the same
 * JSON-RPC bodies on HTTP as on its WebSocket, so the request/response query methods work here. It
 * serves the methods bean-index can answer from its own state: {@code queryNetwork/tip}, {@code
 * queryLedgerState/utxo} (by addresses), and {@code queryLedgerState/governanceProposals} (from the
 * Tier-2 projection). Ogmios is fundamentally a <em>node</em> bridge (ADR-0011 placement note): full
 * chain-sync streaming (the WebSocket {@code nextBlock} firehose) and {@code submitTransaction}
 * require the node's mini-protocols and are out of the index's scope — co-locate the bridge with the
 * node for those. Unknown methods return a JSON-RPC {@code -32601} error.
 */
public final class OgmiosServer implements AutoCloseable {

  private static final HexFormat HEX = HexFormat.of();

  private final InMemoryIndex index;
  private final LedgerProjection projection; // nullable: governance/pool queries need Tier-2
  private HttpServer server;

  public OgmiosServer(InMemoryIndex index) {
    this(index, null);
  }

  public OgmiosServer(InMemoryIndex index, LedgerProjection projection) {
    this.index = Objects.requireNonNull(index, "index");
    this.projection = projection;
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
    String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    Object idValue = null;
    try {
      @SuppressWarnings("unchecked")
      Map<String, Object> request = (Map<String, Object>) JsonParser.parse(body);
      idValue = request.get("id");
      String method = (String) request.get("method");
      @SuppressWarnings("unchecked")
      Map<String, Object> params =
          request.get("params") instanceof Map<?, ?> p ? (Map<String, Object>) p : Map.of();

      String result;
      synchronized (index) {
        result = dispatch(method, params);
      }
      if (result == null) {
        respond(ex, 200, error(method, idValue, -32601, "method not found: " + method));
      } else {
        respond(
            ex,
            200,
            Json.obj().str("jsonrpc", "2.0").str("method", method).raw("result", result).raw("id", idJson(idValue)).build());
      }
    } catch (RuntimeException bad) {
      respond(ex, 200, error(null, idValue, -32700, "parse error: " + bad.getMessage()));
    }
  }

  /** Returns the JSON result fragment, or null if the method is unknown. */
  private String dispatch(String method, Map<String, Object> params) {
    return switch (method == null ? "" : method) {
      case "queryNetwork/tip" -> tip();
      case "queryLedgerState/utxo" -> utxo(params);
      case "queryLedgerState/governanceProposals" -> governanceProposals();
      default -> null;
    };
  }

  private String tip() {
    return index
        .tip()
        .map(t -> Json.obj().num("slot", t.slot()).str("id", t.hashHex()).build())
        .orElse(Json.string("origin"));
  }

  private String utxo(Map<String, Object> params) {
    Json.Arr arr = Json.arr();
    if (params.get("addresses") instanceof List<?> addresses) {
      for (Object a : addresses) {
        byte[] address = Bech32.decode(String.valueOf(a)).data();
        for (Match m : index.matchesByAddress(address)) {
          if (m.isUnspent()) {
            arr.raw(utxoEntry(m));
          }
        }
      }
    }
    return arr.build();
  }

  private static String utxoEntry(Match m) {
    return Json.obj()
        .raw("transaction", Json.obj().str("id", m.ref().txIdHex()).build())
        .num("index", m.ref().index())
        .str("address", CardanoAddress.toBech32(m.address()))
        .raw("value", value(m.coin(), m.assets().quantities()))
        .build();
  }

  private static String value(long coin, Map<AssetId, BigInteger> assets) {
    Json.Obj v = Json.obj().raw("ada", Json.obj().num("lovelace", coin).build());
    Map<String, Json.Obj> byPolicy = new LinkedHashMap<>();
    for (Map.Entry<AssetId, BigInteger> e : assets.entrySet()) {
      byPolicy
          .computeIfAbsent(HEX.formatHex(e.getKey().policyId()), p -> Json.obj())
          .num(HEX.formatHex(e.getKey().assetName()), e.getValue());
    }
    byPolicy.forEach((policy, obj) -> v.raw(policy, obj.build()));
    return v.build();
  }

  private String governanceProposals() {
    int count = projection == null ? 0 : projection.tabledProposalCount();
    return Json.obj().num("proposalCount", count).build();
  }

  private static String error(String method, Object id, int code, String message) {
    Json.Obj o = Json.obj().str("jsonrpc", "2.0");
    if (method != null) {
      o.str("method", method);
    }
    return o.raw("error", Json.obj().num("code", code).str("message", message).build())
        .raw("id", idJson(id))
        .build();
  }

  private static String idJson(Object id) {
    if (id == null) {
      return "null";
    }
    if (id instanceof String s) {
      return Json.string(s);
    }
    if (id instanceof Number n) {
      return n.toString();
    }
    return "null";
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
