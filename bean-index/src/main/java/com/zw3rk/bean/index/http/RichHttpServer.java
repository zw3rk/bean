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
import com.zw3rk.bean.index.HandleIndex;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.OutputRef;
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
import java.util.concurrent.Executors;

/**
 * The rich, entity-centric HTTP surface (ADR-0011, Cardanoscan-style presentation) — serves the
 * cross-linked entity graph from {@link EntityApi}: {@code GET /address/{addr}}, {@code
 * /transaction/{txid}}, {@code /asset/{policy.name}}, {@code /policy/{policyId}}, {@code
 * /output/{index@txid}}, {@code /handle/{$name}} (ADA Handle → address). Addresses accept bech32
 * ({@code addr…}/{@code stake…}) or raw hex; assets are {@code policyHex.assetNameHex}; an {@code
 * /address} response also lists the {@code handles} held there. Reads run under {@code
 * synchronized(index)} (the single-writer contract shared with ingest). Backed by the JDK HTTP
 * server (no web dependency).
 */
public final class RichHttpServer implements AutoCloseable {

  private static final HexFormat HEX = HexFormat.of();

  private final InMemoryIndex index;
  private final EntityApi api;
  private HttpServer server;

  public RichHttpServer(InMemoryIndex index) {
    this(index, null);
  }

  public RichHttpServer(InMemoryIndex index, HandleIndex handleIndex) {
    this.index = Objects.requireNonNull(index, "index");
    this.api = new EntityApi(index, handleIndex);
  }

  public int start(int port) throws IOException {
    server = HttpServer.create(new InetSocketAddress(port), 0);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.createContext("/", this::dispatch);
    server.start();
    return server.getAddress().getPort();
  }

  @Override
  public void close() {
    if (server != null) {
      server.stop(0);
    }
  }

  private void dispatch(HttpExchange ex) throws IOException {
    try {
      if (!"GET".equals(ex.getRequestMethod())) {
        respond(ex, 405, Json.obj().str("error", "method not allowed").build());
        return;
      }
      String path = ex.getRequestURI().getPath();
      synchronized (index) {
        route(ex, path);
      }
    } catch (IllegalArgumentException bad) {
      respond(ex, 400, Json.obj().str("error", String.valueOf(bad.getMessage())).build());
    } catch (RuntimeException err) {
      respond(ex, 500, Json.obj().str("error", String.valueOf(err.getMessage())).build());
    }
  }

  private void route(HttpExchange ex, String path) throws IOException {
    if (path.startsWith("/address/")) {
      respond(ex, 200, api.address(addressBytes(segment(path, "/address/"))));
    } else if (path.startsWith("/transaction/")) {
      byte[] txId = HEX.parseHex(segment(path, "/transaction/"));
      respondOrNotFound(ex, api.transaction(txId), "transaction");
    } else if (path.startsWith("/asset/")) {
      respond(ex, 200, api.asset(asset(segment(path, "/asset/"))));
    } else if (path.startsWith("/policy/")) {
      respond(ex, 200, api.policy(HEX.parseHex(segment(path, "/policy/"))));
    } else if (path.startsWith("/output/")) {
      respondOrNotFound(ex, api.output(outputRef(segment(path, "/output/"))), "output");
    } else if (path.startsWith("/handle/")) {
      String name = segment(path, "/handle/");
      Optional<Long> atSlot = atSlot(ex);
      respondOrNotFound(
          ex, atSlot.isPresent() ? api.handleAt(name, atSlot.get()) : api.handle(name), "handle");
    } else {
      respond(ex, 404, Json.obj().str("error", "not found").build());
    }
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
    String query = ex.getRequestURI().getQuery();
    if (query == null) {
      return Optional.empty();
    }
    for (String pair : query.split("&")) {
      int eq = pair.indexOf('=');
      if (eq > 0 && "at_slot".equals(pair.substring(0, eq))) {
        try {
          return Optional.of(Long.parseLong(pair.substring(eq + 1)));
        } catch (NumberFormatException e) {
          throw new IllegalArgumentException("at_slot must be a number");
        }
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
