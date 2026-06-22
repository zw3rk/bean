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

import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.index.leios.LeiosEbIndex;
import com.zw3rk.bean.index.leios.OnChainLeiosIndex;
import com.zw3rk.bean.index.node.TxSubmitter;
import java.nio.charset.StandardCharsets;

/**
 * An Ogmios-compatible JSON-RPC 2.0 bridge (ADR-0011) over HTTP POST — Ogmios accepts the same
 * JSON-RPC bodies on HTTP as on its WebSocket, so the request/response query methods work here. The
 * method dispatch is shared with {@link OgmiosWebSocketServer} via {@link OgmiosRpc}: it serves
 * {@code queryNetwork/tip}, {@code queryLedgerState/utxo} (by addresses), {@code
 * queryLedgerState/governanceProposals}, and — with a {@link TxSubmitter} wired — {@code
 * submitTransaction}. The WebSocket {@code nextBlock} firehose is served by {@link
 * OgmiosWebSocketServer}. Unknown methods return a JSON-RPC {@code -32601} error.
 *
 * <p>Served via {@link QueryHttpTransport}: Helidon by default (HTTP/1.1 + h2c HTTP/2), the legacy
 * JDK server under {@code --legacy-http}.
 */
public final class OgmiosServer implements AutoCloseable {

  private final OgmiosRpc rpc;
  private QueryHttpTransport transport;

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
    this(index, projection, submitter, null);
  }

  /**
   * With a {@link LeiosEbIndex} wired ({@code --leios} on), the {@code queryLeios/*} methods serve
   * the off-chain EB layer; {@code null} leaves them returning a "leios indexing disabled" error.
   */
  public OgmiosServer(
      QueryIndex index, LedgerProjection projection, TxSubmitter submitter, LeiosEbIndex leios) {
    this(index, projection, submitter, leios, null);
  }

  /**
   * As above, plus the always-on on-chain Leios cert index ({@link OnChainLeiosIndex},
   * Phase&nbsp;C) backing {@code queryLeios/onchainCerts}; {@code null} leaves that method
   * reporting "unavailable".
   */
  public OgmiosServer(
      QueryIndex index,
      LedgerProjection projection,
      TxSubmitter submitter,
      LeiosEbIndex leios,
      OnChainLeiosIndex onChainLeios) {
    this.rpc = new OgmiosRpc(index, projection, submitter, leios, onChainLeios);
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
    return transport.start(port, bindHost, this::handle, OgmiosServer::error);
  }

  @Override
  public void close() {
    if (transport != null) {
      transport.close();
      transport = null;
    }
  }

  private HttpReply handle(HttpReq req) {
    // Real Ogmios serves a health document at GET /health (k8s probes / monitoring hit it). Answer
    // it instead of feeding it to the JSON-RPC parser (which used to return a -32700 parse error) —
    // H9.
    if ("GET".equalsIgnoreCase(req.method()) && "/health".equals(req.path())) {
      return HttpReply.json(200, health());
    }
    String body = new String(req.body(), StandardCharsets.UTF_8);
    return HttpReply.json(200, rpc.handleRequest(body));
  }

  /** Backstop for an unexpected failure — JSON-RPC errors are returned 200 by the handler itself. */
  private static HttpReply error(Throwable t) {
    return HttpReply.json(500, Json.obj().str("error", String.valueOf(t.getMessage())).build());
  }

  /** A minimal Ogmios-style health document: connection status + the last known chain tip. */
  private String health() {
    return Json.obj()
        .str("connectionStatus", "connected")
        .raw("lastKnownTip", rpc.tip())
        .str("currentEra", "conway")
        .build();
  }
}
