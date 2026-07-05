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
package com.zw3rk.bean.index.backfill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link ClickHouseClient}: the single reusable HTTP seam every backfill target uses to talk to
 * ClickHouse. Positive — {@code execute} POSTs an arbitrary statement as {@code ?query=} (so DDL /
 * {@code EXCHANGE TABLES} works, not just INSERT), and {@code insertJsonEachRow} POSTs an {@code
 * INSERT … FORMAT JSONEachRow} with the rows as the body. Negative — a non-2xx surfaces as an
 * exception (never swallowed) so a swap never silently half-applies.
 */
final class ClickHouseClientTest {

  private HttpServer server;
  private final List<Recorded> requests = new CopyOnWriteArrayList<>();
  private final AtomicInteger responseCode = new AtomicInteger(200);

  private record Recorded(String method, String query, String body) {}

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          byte[] body = exchange.getRequestBody().readAllBytes();
          String raw = exchange.getRequestURI().getRawQuery();
          String q = raw == null ? "" : raw;
          // ?query=<url-encoded sql>&... — decode just the query param for assertions.
          String sql = "";
          for (String kv : q.split("&")) {
            if (kv.startsWith("query=")) {
              sql = URLDecoder.decode(kv.substring("query=".length()), StandardCharsets.UTF_8);
            }
          }
          requests.add(
              new Recorded(
                  exchange.getRequestMethod(), sql, new String(body, StandardCharsets.UTF_8)));
          exchange.sendResponseHeaders(responseCode.get(), -1);
          exchange.close();
        });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private ClickHouseClient client() {
    int port = server.getAddress().getPort();
    return new ClickHouseClient(
        HttpClient.newHttpClient(), "http://127.0.0.1:" + port, "sentry", "", "");
  }

  @Test
  void executePostsArbitraryDdlAsQuery() {
    try (ClickHouseClient c = client()) {
      c.execute("EXCHANGE TABLES sentry.foo AND sentry.foo__shadow");

      assertEquals(1, requests.size());
      Recorded r = requests.get(0);
      assertEquals("POST", r.method());
      assertEquals("EXCHANGE TABLES sentry.foo AND sentry.foo__shadow", r.query());
      assertTrue(r.body().isEmpty(), "a DDL statement carries no body");
    }
  }

  @Test
  void insertJsonEachRowPostsInsertWithBody() {
    try (ClickHouseClient c = client()) {
      c.insertJsonEachRow("backfill_progress", "{\"job\":\"x\"}\n");

      assertEquals(1, requests.size());
      Recorded r = requests.get(0);
      assertEquals("POST", r.method());
      assertTrue(r.query().contains("INSERT INTO sentry.backfill_progress"), r.query());
      assertTrue(r.query().contains("FORMAT JSONEachRow"), r.query());
      assertEquals("{\"job\":\"x\"}\n", r.body());
    }
  }

  @Test
  void nonSuccessThrows() {
    responseCode.set(500);
    try (ClickHouseClient c = client()) {
      assertThrows(
          UncheckedIOException.class,
          () -> c.execute("EXCHANGE TABLES a AND b"),
          "a 5xx on a swap must surface, never be swallowed");
    }
  }
}
