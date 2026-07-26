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
package com.zw3rk.bean.sentry.body;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

final class HttpBodyFetcherTest {

  private HttpServer server;
  private String baseUrl;
  private final AtomicReference<String> requestMethod = new AtomicReference<>();
  private final AtomicReference<String> requestPath = new AtomicReference<>();

  @BeforeEach
  void startServer() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          requestMethod.set(exchange.getRequestMethod());
          requestPath.set(exchange.getRequestURI().getPath());
          if (exchange.getRequestURI().getPath().endsWith("/missing")) {
            exchange.sendResponseHeaders(404, -1);
          } else {
            byte[] body = "body-bytes".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
          }
          exchange.close();
        });
    server.start();
    baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/coordinator";
  }

  @AfterEach
  void stopServer() {
    server.stop(0);
    Thread.interrupted();
  }

  @Test
  void getsTheExactPublicBodyPathAndReturnsA200Body() {
    HttpBodyFetcher fetcher = new HttpBodyFetcher(baseUrl);

    byte[] body = fetcher.apply("preview/tx/abcd").orElseThrow();

    assertArrayEquals("body-bytes".getBytes(StandardCharsets.UTF_8), body);
    assertEquals("GET", requestMethod.get());
    assertEquals("/coordinator/v1/bodies/preview/tx/abcd", requestPath.get());
  }

  @Test
  void trailingSlashDoesNotChangeTheRequestPath() {
    HttpBodyFetcher fetcher = new HttpBodyFetcher(baseUrl + "/");

    assertTrue(fetcher.apply("preview/block/abcd").isPresent());
    assertEquals("/coordinator/v1/bodies/preview/block/abcd", requestPath.get());
  }

  @Test
  void non200AndIoFailureAreTransientMisses() {
    HttpBodyFetcher fetcher = new HttpBodyFetcher(baseUrl);
    assertTrue(fetcher.apply("preview/tx/missing").isEmpty());

    server.stop(0);
    assertTrue(fetcher.apply("preview/tx/after-stop").isEmpty());
  }

  @Test
  void interruptionIsPreservedAndReportedAsATransientMiss() {
    HttpBodyFetcher fetcher = new HttpBodyFetcher(baseUrl);
    Thread.currentThread().interrupt();

    assertTrue(fetcher.apply("preview/tx/interrupted").isEmpty());
    assertTrue(Thread.currentThread().isInterrupted());
  }
}
