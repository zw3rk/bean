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
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.function.Function;

/**
 * The legacy {@link QueryHttpTransport}: the JDK reference {@code com.sun.net.httpserver} (HTTP/1.1,
 * virtual-thread executor), selected by {@code --legacy-http}. It marshals the same transport-neutral
 * {@link HttpReq}/{@link HttpReply} model as {@link HelidonHttpTransport}, so a server's
 * {@link HttpRoute} runs identically on both — the basis for the byte-for-byte cross-check during the
 * Step-3 rollout.
 *
 * <p>The request body is bounded to {@link HelidonHttpServer#DEFAULT_MAX_PAYLOAD_BYTES} (parity with
 * the Helidon listener; an oversized body is rejected 413). The JDK server has no direct equivalent
 * of Helidon's connection/stream caps — the legacy path is the fallback, not the high-concurrency
 * target, so those bounds are intentionally not reproduced here.
 */
public final class JdkHttpTransport implements QueryHttpTransport {

  private static final int STOP_DELAY_SECONDS = 1;
  private static final long MAX_BODY = HelidonHttpServer.DEFAULT_MAX_PAYLOAD_BYTES;

  private HttpServer server;
  private ExecutorService executor;

  @Override
  public int start(
      int port, String bindHost, HttpRoute route, Function<Throwable, HttpReply> errorMapper) {
    if (server != null) {
      throw new IllegalStateException("server already started");
    }
    try {
      server = HttpServer.create(address(port, bindHost), 0);
    } catch (IOException e) {
      throw new UncheckedIOException("failed to bind JDK HTTP server", e);
    }
    executor = HttpServerRuntime.newExecutor();
    server.setExecutor(executor);
    server.createContext("/", ex -> dispatch(ex, route, errorMapper));
    server.start();
    return server.getAddress().getPort();
  }

  private static InetSocketAddress address(int port, String bindHost) {
    return bindHost == null || bindHost.isBlank()
        ? new InetSocketAddress(port)
        : new InetSocketAddress(bindHost, port);
  }

  private void dispatch(HttpExchange ex, HttpRoute route, Function<Throwable, HttpReply> errorMapper)
      throws IOException {
    byte[] body;
    try (InputStream is = ex.getRequestBody()) {
      // Read one past the cap so an exactly-cap body is accepted but anything larger trips 413.
      body = is.readNBytes((int) Math.min(MAX_BODY + 1, Integer.MAX_VALUE));
    }
    if (body.length > MAX_BODY) {
      writeReply(ex, ex.getRequestMethod(), HttpReply.json(413, "{\"error\":\"request entity too large\"}"));
      return;
    }
    Map<String, String> q = QueryParams.parse(ex.getRequestURI().getRawQuery());
    HttpReq in =
        new HttpReq(
            ex.getRequestMethod(),
            ex.getRequestURI().getPath(),
            q::get,
            name -> ex.getRequestHeaders().getFirst(name), // com.sun Headers is case-insensitive
            body);
    HttpReply out;
    try {
      out = route.handle(in);
    } catch (Throwable t) {
      out = errorMapper.apply(t);
    }
    writeReply(ex, in.method(), out);
  }

  /** Write status + optional Content-Type + body; a HEAD response carries no body (RFC 9110). */
  private static void writeReply(HttpExchange ex, String method, HttpReply out) throws IOException {
    if (out.contentType() != null) {
      ex.getResponseHeaders().set("Content-Type", out.contentType());
    }
    byte[] bytes = out.body() == null ? new byte[0] : out.body();
    if ("HEAD".equals(method) || bytes.length == 0) {
      ex.sendResponseHeaders(out.status(), -1); // -1: no response body
      ex.close();
      return;
    }
    ex.sendResponseHeaders(out.status(), bytes.length);
    try (OutputStream os = ex.getResponseBody()) {
      os.write(bytes);
    }
  }

  @Override
  public void close() {
    if (server != null) {
      server.stop(STOP_DELAY_SECONDS);
      server = null;
    }
    if (executor != null) {
      HttpServerRuntime.shutdownExecutor(executor);
      executor = null;
    }
  }
}
