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
package com.zw3rk.bean.index.cnt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import com.zw3rk.bean.index.anchor.AddressPolicy;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link Cip26HttpBackend}: it reuses {@code AnchorResolver}'s hardening (no-redirect client, SSRF
 * {@link AddressPolicy} guard, {@code maxBytes} cap, request timeout). Functional cases use an
 * allow-all policy against a loopback stub; the guard cases use the default block-private policy.
 */
final class Cip26HttpBackendTest {

  private HttpServer server;
  private byte[] body = new byte[0];
  private int code = 200;

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          exchange.sendResponseHeaders(code, body.length == 0 ? -1 : body.length);
          if (body.length > 0) {
            exchange.getResponseBody().write(body);
          }
          exchange.close();
        });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private String base() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  private Cip26HttpBackend allowAll(long maxBytes) {
    return new Cip26HttpBackend(
        HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(),
        addr -> true,
        maxBytes,
        Duration.ofSeconds(20),
        base());
  }

  @Test
  void fetchesBodyOn200() throws Exception {
    body = "{\"subject\":\"ab\"}".getBytes(StandardCharsets.UTF_8);
    code = 200;
    Optional<String> got = allowAll(1 << 20).fetchMapping("ab");
    assertTrue(got.isPresent());
    assertEquals("{\"subject\":\"ab\"}", got.get());
  }

  @Test
  void emptyOn404() throws Exception {
    body = new byte[0];
    code = 404;
    assertTrue(allowAll(1 << 20).fetchMapping("missing").isEmpty(), "404 → no entry");
  }

  @Test
  void throwsOnNon200Non404() {
    code = 500;
    assertThrows(IOException.class, () -> allowAll(1 << 20).fetchMapping("x"), "5xx is transient");
  }

  @Test
  void oversizeBodyRejected() {
    body = new byte[100];
    code = 200;
    assertThrows(
        IOException.class,
        () -> allowAll(16).fetchMapping("big"),
        "a body over maxBytes is refused, never truncated-and-parsed");
  }

  @Test
  void ssrfGuardBlocksPrivateAddressUnderDefaultPolicy() {
    // The default block-private policy refuses the loopback stub before any fetch.
    Cip26HttpBackend guarded = Cip26HttpBackend.of(base());
    assertThrows(
        IOException.class, () -> guarded.fetchMapping("ab"), "SSRF guard refuses loopback");
  }

  @Test
  void refusesNonHttpScheme() {
    Cip26HttpBackend backend =
        new Cip26HttpBackend(
            HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(),
            AddressPolicy.blockPrivate(),
            1 << 20,
            Duration.ofSeconds(5),
            "file:///etc");
    assertThrows(
        IOException.class, () -> backend.fetchMapping("passwd"), "non-http scheme refused");
  }
}
