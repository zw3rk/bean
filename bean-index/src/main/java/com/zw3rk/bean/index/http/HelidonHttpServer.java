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

import static java.nio.charset.StandardCharsets.UTF_8;

import io.helidon.http.HeaderNames;
import io.helidon.http.Status;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http2.Http2Config;
import java.time.Duration;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * Step 3 transport: a thin adapter over the Helidon Níma WebServer (virtual-thread-native, blocking,
 * HTTP/1.1 + <b>h2c</b> cleartext HTTP/2 — TLS/ALPN h2 is not configured here, so behind a
 * TLS-terminating load balancer). It exposes just the surface the bean-index query handlers need —
 * method, path, a query lookup, a header lookup, and the request body — so each server keeps its
 * existing route/JSON logic and only its bootstrap + the response boundary move here.
 *
 * <p>Hardening: the request body is size-capped ({@link #DEFAULT_MAX_PAYLOAD_BYTES}); connections,
 * concurrent requests, and idle time are bounded; shutdown drains in-flight requests for up to
 * {@link #DEFAULT_SHUTDOWN_GRACE}. An uncaught exception from a {@link Route} is mapped by the
 * supplied error mapper (default: a JSON 500) rather than leaking Helidon's {@code text/plain} page.
 */
public final class HelidonHttpServer {

  /** Max request body buffered in memory (Helidon's default is unlimited — a memory-DoS surface). */
  static final long DEFAULT_MAX_PAYLOAD_BYTES = 8L << 20; // 8 MiB — generous vs any Conway tx

  static final int DEFAULT_MAX_CONNECTIONS = 4096;
  static final int DEFAULT_MAX_CONCURRENT_REQUESTS = 4096;
  static final int DEFAULT_MAX_HTTP2_STREAMS = 256; // Helidon default is 8192/conn (stream-flood DoS)
  static final Duration DEFAULT_IDLE_TIMEOUT = Duration.ofSeconds(60);
  static final Duration DEFAULT_SHUTDOWN_GRACE = Duration.ofSeconds(10);

  /** Backstop for an uncaught Route exception — a clean JSON 500 (servers should map their own). */
  private static final Function<Throwable, Reply> DEFAULT_ERROR_MAPPER =
      t -> new Reply(500, "application/json", "{\"error\":\"internal server error\"}".getBytes(UTF_8));

  /**
   * A request the route logic reads: method, path, query/header lookups, and the body. The
   * {@code query}/{@code header} lookups read the live Helidon request, so a {@link Req} is valid
   * only during the {@link Route}'s {@code handle()} call — do not retain it or call {@link #q}/
   * {@link #header} after responding or off-thread. {@code body} is an eager snapshot.
   */
  public record Req(
      String method,
      String path,
      UnaryOperator<String> query,
      UnaryOperator<String> header,
      byte[] body) {

    /** The (first) query parameter {@code name}, or empty if absent. */
    public Optional<String> q(String name) {
      return Optional.ofNullable(query.apply(name));
    }

    /** The (first) request header {@code name}, or empty if absent. Case-insensitive. */
    public Optional<String> header(String name) {
      return Optional.ofNullable(header.apply(name));
    }
  }

  /** The route's reply: HTTP status, content type (nullable), and body bytes. */
  public record Reply(int status, String contentType, byte[] body) {}

  /** The bean-index route logic, transport-agnostic. It should map its own errors to a {@link Reply}. */
  @FunctionalInterface
  public interface Route {
    Reply handle(Req req);
  }

  private volatile WebServer server;

  /** Start on {@code bindHost}:{@code port} (port 0 = ephemeral); returns the bound port. */
  public int start(int port, String bindHost, Route route) {
    return start(port, bindHost, route, DEFAULT_ERROR_MAPPER);
  }

  /**
   * As {@link #start(int, String, Route)}, but {@code errorMapper} turns an uncaught {@link Route}
   * exception into a {@link Reply} so each server preserves its own error status + JSON shape.
   */
  public int start(int port, String bindHost, Route route, Function<Throwable, Reply> errorMapper) {
    if (server != null) {
      throw new IllegalStateException("server already started");
    }
    var builder =
        WebServer.builder()
            .port(port)
            .maxPayloadSize(DEFAULT_MAX_PAYLOAD_BYTES)
            .maxTcpConnections(DEFAULT_MAX_CONNECTIONS)
            .maxConcurrentRequests(DEFAULT_MAX_CONCURRENT_REQUESTS)
            .idleConnectionTimeout(DEFAULT_IDLE_TIMEOUT)
            .shutdownGracePeriod(DEFAULT_SHUTDOWN_GRACE)
            .addProtocol(Http2Config.builder().maxConcurrentStreams(DEFAULT_MAX_HTTP2_STREAMS).build())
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
                                  name -> req.query().first(name).orElse(null),
                                  name -> req.headers().first(HeaderNames.create(name)).orElse(null),
                                  body);
                          Reply out;
                          try {
                            out = route.handle(in);
                          } catch (Throwable t) {
                            out = errorMapper.apply(t);
                          }
                          res.status(Status.create(out.status()));
                          if (out.contentType() != null) {
                            res.header(HeaderNames.CONTENT_TYPE, out.contentType());
                          }
                          // HEAD: same status/headers as GET but no body (RFC 9110).
                          if ("HEAD".equals(in.method())) {
                            res.send();
                          } else {
                            res.send(out.body());
                          }
                        }));
    if (bindHost != null && !bindHost.isBlank()) {
      builder.host(bindHost);
    }
    server = builder.build().start();
    return server.port();
  }

  public void stop() {
    WebServer s = server;
    if (s != null) {
      s.stop();
      server = null;
    }
  }
}
