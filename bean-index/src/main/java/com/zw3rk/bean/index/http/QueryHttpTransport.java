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

import java.util.function.Function;

/**
 * The transport seam for the bean-index query surfaces (Step 3, lode/plan/bean-index-100k-scaling.md).
 * A server expresses its routing once as an {@link HttpRoute} and hands it to a transport, which owns
 * the socket lifecycle and the request/response marshalling. Two implementations exist so the
 * migration can roll out server-by-server and fall back per the {@code --legacy-http} flag:
 *
 * <ul>
 *   <li>{@link HelidonHttpTransport} — Helidon Níma, virtual-thread-native HTTP/1.1 + h2c HTTP/2;
 *       the default, validated faster at high concurrency by {@code TransportThroughputBenchmark}.
 *   <li>{@link JdkHttpTransport} — the reference JDK {@code com.sun.net.httpserver} (HTTP/1.1), the
 *       fallback. Running the <em>same</em> {@link HttpRoute} on both is how each migrated server is
 *       cross-checked byte-for-byte.
 * </ul>
 *
 * <p>Implementations are single-start: {@link #start} once, then {@link #close}.
 */
public interface QueryHttpTransport extends AutoCloseable {

  /**
   * Start serving {@code route} on {@code bindHost}:{@code port} (port 0 = ephemeral; a null/blank
   * host binds the wildcard address). An uncaught {@link HttpRoute} exception is mapped to a reply by
   * {@code errorMapper}. Returns the bound port.
   */
  int start(int port, String bindHost, HttpRoute route, Function<Throwable, HttpReply> errorMapper);

  @Override
  void close();

  /**
   * The transport selected by the {@code --legacy-http} flag: the JDK reference server when {@code
   * legacy} is true, otherwise Helidon. One instance per server (single-start).
   */
  static QueryHttpTransport create(boolean legacy) {
    return legacy ? new JdkHttpTransport() : new HelidonHttpTransport();
  }
}
