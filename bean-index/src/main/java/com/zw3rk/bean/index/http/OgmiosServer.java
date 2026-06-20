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
import com.zw3rk.bean.index.node.TxSubmitter;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;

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

  public OgmiosServer(InMemoryIndex index) {
    this(index, null, null);
  }

  public OgmiosServer(InMemoryIndex index, LedgerProjection projection) {
    this(index, projection, null);
  }

  /**
   * With a {@link TxSubmitter} (e.g. an {@code N2cClient}) wired, {@code submitTransaction} works.
   */
  public OgmiosServer(InMemoryIndex index, LedgerProjection projection, TxSubmitter submitter) {
    this.rpc = new OgmiosRpc(index, projection, submitter);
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
    respond(ex, 200, rpc.handleRequest(body));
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
