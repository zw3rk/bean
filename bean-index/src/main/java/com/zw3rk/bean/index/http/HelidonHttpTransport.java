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
 * The default {@link QueryHttpTransport}: Helidon Níma (virtual-thread-native HTTP/1.1 + h2c HTTP/2).
 * A thin delegate to {@link HelidonHttpServer} — the marshalling and hardening live there.
 */
public final class HelidonHttpTransport implements QueryHttpTransport {

  private final HelidonHttpServer server = new HelidonHttpServer();

  @Override
  public int start(
      int port, String bindHost, HttpRoute route, Function<Throwable, HttpReply> errorMapper) {
    return server.start(port, bindHost, route, errorMapper);
  }

  @Override
  public void close() {
    server.stop();
  }
}
