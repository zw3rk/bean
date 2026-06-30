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
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.index.node.TxSubmitter;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;

/**
 * An Ogmios-compatible JSON-RPC 2.0 bridge (ADR-0011) over HTTP POST — Ogmios accepts the same
 * JSON-RPC bodies on HTTP as on its WebSocket, so the request/response query methods work here. The
 * method dispatch is shared with {@link OgmiosWebSocketServer} via {@link OgmiosRpc}: it serves
 * {@code queryNetwork/tip}, {@code queryLedgerState/utxo} (by addresses), {@code
 * queryLedgerState/governanceProposals}, and — with a {@link TxSubmitter} wired — {@code
 * submitTransaction}. The WebSocket {@code nextBlock} firehose is served by {@link
 * OgmiosWebSocketServer}. Unknown methods return a JSON-RPC {@code -32601} error.
 */
public final class OgmiosServer implements AutoCloseable {

  private final OgmiosRpc rpc;
  private HttpServer server;
  private ExecutorService executor;

  public OgmiosServer(QueryIndex index) {
    this(index, null, null);
  }

  public OgmiosServer(QueryIndex index, LedgerProjection projection) {
    this(index, projection, null);
  }

  /**
   * With a {@link TxSubmitter} (e.g. an {@code N2cClient}) wired, {@code submitTransaction} works.
   */
  public OgmiosServer(QueryIndex index, LedgerProjection projection, TxSubmitter submitter) {
    this.rpc = new OgmiosRpc(index, projection, submitter);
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
    // Real Ogmios serves a health document at GET /health (k8s probes / monitoring hit it). Answer
    // it instead of feeding it to the JSON-RPC parser (which used to return a -32700 parse error) —
    // H9.
    if ("GET".equalsIgnoreCase(ex.getRequestMethod())
        && "/health".equals(ex.getRequestURI().getPath())) {
      respond(ex, 200, health());
      return;
    }
    String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    respond(ex, 200, rpc.handleRequest(body));
  }

  /** A minimal Ogmios-style health document: connection status + the last known chain tip. */
  private String health() {
    return Json.obj()
        .str("connectionStatus", "connected")
        .raw("lastKnownTip", rpc.tip())
        .str("currentEra", "conway")
        .build();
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
