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

import io.helidon.http.HeaderNames;
import io.helidon.http.Status;
import io.helidon.webserver.WebServer;
import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * Step 3 transport: a thin adapter over the Helidon Níma WebServer (virtual-thread-native, blocking,
 * HTTP/1.1 + HTTP/2). It exposes just the surface the bean-index query handlers need — method, path,
 * a query lookup, and the request body — so each server keeps its existing route/JSON logic and only
 * its bootstrap + the response boundary move here. HTTP/2 is enabled by the
 * {@code helidon-webserver-http2} module on the classpath (h2c upgrade / prior-knowledge).
 */
public final class HelidonHttpServer {

  /** A request the route logic reads: method, path, a {@code name -> value} query lookup, body. */
  public record Req(String method, String path, UnaryOperator<String> query, byte[] body) {
    /** The query parameter {@code name}, or empty if absent. */
    public Optional<String> q(String name) {
      return Optional.ofNullable(query.apply(name));
    }
  }

  /** The route's reply: HTTP status, content type, and body bytes. */
  public record Reply(int status, String contentType, byte[] body) {}

  /** The bean-index route logic, transport-agnostic. */
  @FunctionalInterface
  public interface Route {
    Reply handle(Req req);
  }

  private WebServer server;

  /** Start on {@code bindHost}:{@code port} (port 0 = ephemeral); returns the bound port. */
  public int start(int port, String bindHost, Route route) {
    var builder =
        WebServer.builder()
            .port(port)
            .routing(
                r ->
                    r.any(
                        (req, res) -> {
                          // GET query routes have no body; only read it when present (POST submit).
                          byte[] body =
                              req.content().hasEntity()
                                  ? req.content().as(byte[].class)
                                  : new byte[0];
                          Req in =
                              new Req(
                                  req.prologue().method().text(),
                                  req.path().path(),
                                  name -> req.query().contains(name) ? req.query().get(name) : null,
                                  body);
                          Reply out = route.handle(in);
                          res.status(Status.create(out.status()));
                          if (out.contentType() != null) {
                            res.header(HeaderNames.CONTENT_TYPE, out.contentType());
                          }
                          res.send(out.body());
                        }));
    if (bindHost != null && !bindHost.isBlank()) {
      builder.host(bindHost);
    }
    server = builder.build().start();
    return server.port();
  }

  public void stop() {
    if (server != null) {
      server.stop();
      server = null;
    }
  }
}
