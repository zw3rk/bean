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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link ClickHouseTableTarget}: build into {@code <table>__shadow}, atomically swap in with {@code
 * EXCHANGE TABLES}. The load-bearing invariants:
 *
 * <ul>
 *   <li><b>Shadow build never touches live</b> — every INSERT during the fold targets the {@code
 *       __shadow} table; the live table receives no write until the swap.
 *   <li><b>Swap is atomic</b> — commit issues a single {@code EXCHANGE TABLES live AND shadow} per
 *       table (readers never see a half-built table), then drops the (now-old) shadow.
 *   <li><b>Idempotent</b> — a second commit is a no-op; abort after a fold drops the shadow and
 *       issues no EXCHANGE, so live is left exactly as it was.
 * </ul>
 */
final class ClickHouseTableTargetTest {

  private HttpServer server;
  private final List<String> statements = new CopyOnWriteArrayList<>();

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          exchange.getRequestBody().readAllBytes();
          String raw = exchange.getRequestURI().getRawQuery();
          for (String kv : (raw == null ? "" : raw).split("&")) {
            if (kv.startsWith("query=")) {
              statements.add(
                  URLDecoder.decode(kv.substring("query=".length()), StandardCharsets.UTF_8));
            }
          }
          exchange.sendResponseHeaders(200, -1);
          exchange.close();
        });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private ClickHouseTableTarget target(String... tables) {
    int port = server.getAddress().getPort();
    ClickHouseClient client =
        new ClickHouseClient(
            HttpClient.newHttpClient(), "http://127.0.0.1:" + port, "sentry", "", "");
    return new ClickHouseTableTarget(client, List.of(tables));
  }

  private boolean anyMatch(String needle) {
    return statements.stream().anyMatch(s -> s.contains(needle));
  }

  @Test
  void beginShadowClonesTheSchemaIntoAFreshShadowTable() {
    try (ClickHouseTableTarget t = target("block_header")) {
      t.beginShadow();
      assertTrue(
          anyMatch("DROP TABLE IF EXISTS sentry.block_header__shadow"),
          "a stale shadow is cleared first: " + statements);
      assertTrue(
          anyMatch("CREATE TABLE sentry.block_header__shadow AS sentry.block_header"),
          "shadow clones the live schema+engine: " + statements);
    }
  }

  @Test
  void foldWritesOnlyToTheShadowNeverToLive() {
    try (ClickHouseTableTarget t = target("block_header")) {
      t.beginShadow();
      t.shadowRowSink().accept("block_header", "{\"block_no\":1}");
      t.shadowRowSink().accept("block_header", "{\"block_no\":2}");
      t.flushShadow();

      assertTrue(anyMatch("INSERT INTO sentry.block_header__shadow"), statements.toString());
      assertFalse(
          statements.stream().anyMatch(s -> s.contains("INSERT INTO sentry.block_header ")),
          "the live table must receive no INSERT during the shadow build: " + statements);
    }
  }

  @Test
  void commitExchangesAtomicallyThenDropsTheOldShadow() {
    try (ClickHouseTableTarget t = target("block_header")) {
      t.beginShadow();
      t.shadowRowSink().accept("block_header", "{\"block_no\":1}");
      t.commit();

      assertTrue(
          anyMatch("EXCHANGE TABLES sentry.block_header AND sentry.block_header__shadow"),
          "the swap is a single atomic EXCHANGE per table: " + statements);
      assertTrue(
          anyMatch("DROP TABLE IF EXISTS sentry.block_header__shadow"),
          "the now-old shadow is dropped after the swap: " + statements);
    }
  }

  @Test
  void commitIsIdempotent() {
    try (ClickHouseTableTarget t = target("block_header")) {
      t.beginShadow();
      t.commit();
      long exchangesAfterFirst =
          statements.stream().filter(s -> s.startsWith("EXCHANGE TABLES")).count();
      t.commit(); // second commit must not swap again (would swap the data back out)
      long exchangesAfterSecond =
          statements.stream().filter(s -> s.startsWith("EXCHANGE TABLES")).count();
      assertEquals(exchangesAfterFirst, exchangesAfterSecond, "a second commit is a no-op");
    }
  }

  @Test
  void abortDropsShadowAndLeavesLiveUntouched() {
    try (ClickHouseTableTarget t = target("block_header")) {
      t.beginShadow();
      t.shadowRowSink().accept("block_header", "{\"block_no\":1}");
      t.abort();

      assertFalse(
          statements.stream().anyMatch(s -> s.startsWith("EXCHANGE TABLES")),
          "abort must never swap — live stays exactly as it was: " + statements);
      assertTrue(
          anyMatch("DROP TABLE IF EXISTS sentry.block_header__shadow"),
          "abort discards the half-built shadow: " + statements);
    }
  }

  @Test
  void multiTableBackfillSwapsEachTable() {
    try (ClickHouseTableTarget t = target("block_header", "pool_dim")) {
      t.beginShadow();
      t.commit();
      assertTrue(anyMatch("EXCHANGE TABLES sentry.block_header AND sentry.block_header__shadow"));
      assertTrue(anyMatch("EXCHANGE TABLES sentry.pool_dim AND sentry.pool_dim__shadow"));
    }
  }
}
