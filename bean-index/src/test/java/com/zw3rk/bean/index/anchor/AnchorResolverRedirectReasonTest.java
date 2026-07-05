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
package com.zw3rk.bean.index.anchor;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * ADR-0036: the three redirect-path {@link AnchorResolver.FailReason}s — {@code
 * TOO_MANY_REDIRECTS}, {@code REDIRECT_NO_LOCATION}, {@code BAD_REDIRECT_LOCATION} — that the merged
 * {@code UNFETCHABLE} bucket used to hide. Uses a tiny loopback router modelling each 3xx edge case.
 */
final class AnchorResolverRedirectReasonTest {

  private HttpServer server;
  private String base;

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    base = "http://127.0.0.1:" + server.getAddress().getPort();
    server.createContext("/", this::route);
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private void route(HttpExchange x) throws IOException {
    String path = x.getRequestURI().getPath();
    switch (path) {
      case "/loop-a" -> redirect(x, "/loop-b");
      case "/loop-b" -> redirect(x, "/loop-a");
      case "/no-location" -> {
        x.sendResponseHeaders(302, -1); // a 3xx with nothing to follow
        x.close();
      }
      case "/bad-location" -> redirect(x, "ht tp://bad host/x"); // unparseable Location
      default -> {
        x.sendResponseHeaders(404, -1);
        x.close();
      }
    }
  }

  private static void redirect(HttpExchange x, String location) throws IOException {
    x.getResponseHeaders().set("Location", location);
    x.sendResponseHeaders(302, -1);
    x.close();
  }

  private static AnchorResolver resolver() {
    return new AnchorResolver(
        HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(),
        addr -> true,
        1 << 20,
        Duration.ofSeconds(5));
  }

  @Test
  void redirectLoopCarriesTooManyRedirects() {
    AnchorResolver.Result r = resolver().resolve(base + "/loop-a", new byte[32]);
    assertEquals(AnchorResolver.Verdict.UNFETCHABLE, r.verdict());
    assertEquals(AnchorResolver.FailReason.TOO_MANY_REDIRECTS, r.reason());
  }

  @Test
  void redirectWithoutLocationCarriesRedirectNoLocation() {
    AnchorResolver.Result r = resolver().resolve(base + "/no-location", new byte[32]);
    assertEquals(AnchorResolver.Verdict.UNFETCHABLE, r.verdict());
    assertEquals(AnchorResolver.FailReason.REDIRECT_NO_LOCATION, r.reason());
  }

  @Test
  void malformedRedirectLocationCarriesBadRedirectLocation() {
    AnchorResolver.Result r = resolver().resolve(base + "/bad-location", new byte[32]);
    assertEquals(AnchorResolver.Verdict.BLOCKED, r.verdict());
    assertEquals(AnchorResolver.FailReason.BAD_REDIRECT_LOCATION, r.reason());
  }
}
