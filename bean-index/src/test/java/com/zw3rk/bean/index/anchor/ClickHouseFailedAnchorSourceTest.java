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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import com.zw3rk.bean.index.backfill.ClickHouseClient;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * ADR-0036: {@link ClickHouseFailedAnchorSource} SELECTs the current UNFETCHABLE/MISMATCH set from
 * {@code sentry.metadata_anchor} (dedup latest-per-key so a resolved anchor is not re-hit) and
 * parses the {@code JSONEachRow} response into {@link AnchorRetryJob.FailedAnchor}s. A stub HTTP
 * server stands in for ClickHouse.
 */
final class ClickHouseFailedAnchorSourceTest {

  private HttpServer server;
  private final AtomicReference<String> lastQuery = new AtomicReference<>();
  private volatile String responseBody = "";

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          exchange.getRequestBody().readAllBytes();
          String raw = exchange.getRequestURI().getRawQuery();
          // strip the leading "query=" and any trailing settings
          String q = raw.startsWith("query=") ? raw.substring("query=".length()) : raw;
          int amp = q.indexOf('&');
          if (amp >= 0) {
            q = q.substring(0, amp);
          }
          lastQuery.set(URLDecoder.decode(q, StandardCharsets.UTF_8));
          byte[] body = responseBody.getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(200, body.length == 0 ? -1 : body.length);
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

  private ClickHouseClient client() {
    int port = server.getAddress().getPort();
    return new ClickHouseClient(
        HttpClient.newHttpClient(), "http://127.0.0.1:" + port, "sentry", "", "");
  }

  @Test
  void selectsFailedSetAndParsesJsonEachRow() {
    responseBody =
        "{\"network\":\"mainnet\",\"anchor_kind\":\"pool\",\"subject_id\":\"aa\","
            + "\"anchor_url\":\"https://tinyurl.com/x\",\"anchor_hash\":\"deadbeef\",\"first_seen\":100}\n"
            + "{\"network\":\"mainnet\",\"anchor_kind\":\"pool\",\"subject_id\":\"bb\","
            + "\"anchor_url\":\"https://gone.example/m\",\"anchor_hash\":\"cafe\",\"first_seen\":200}\n";

    List<AnchorRetryJob.FailedAnchor> got =
        new ClickHouseFailedAnchorSource(client(), "").readFailedAnchors();

    String sql = lastQuery.get();
    assertTrue(sql.contains("metadata_anchor"), "reads from metadata_anchor");
    assertTrue(sql.contains("anchor_url != ''"), "only anchors that carry a URL");
    assertTrue(
        sql.contains("'UNFETCHABLE'") && sql.contains("'MISMATCH'"),
        "only the failed verdicts");
    assertTrue(sql.contains("argMax"), "dedup to the latest verdict per key (skip already-OK)");

    assertEquals(2, got.size());
    assertEquals("aa", got.get(0).subjectId());
    assertEquals("https://tinyurl.com/x", got.get(0).anchorUrl());
    assertEquals("deadbeef", got.get(0).anchorHashHex());
    assertEquals(100L, got.get(0).firstSeenOnchain());
    assertEquals("bb", got.get(1).subjectId());
    assertEquals(200L, got.get(1).firstSeenOnchain());
  }

  @Test
  void networkFilterIsAppliedWhenGiven() {
    responseBody = "";
    new ClickHouseFailedAnchorSource(client(), "preview").readFailedAnchors();
    assertTrue(lastQuery.get().contains("network = 'preview'"), "restricts to the given network");
  }

  /**
   * Regression for {@code bad3db639}: ClickHouse 24.3 rejects filtering an {@code argMax} alias in
   * an outer {@code WHERE} with Code 184 ({@code ILLEGAL_AGGREGATION}). Keep the verdict predicate
   * on the grouped aggregate itself. An outer projection remains valid for renaming {@code url} to
   * the {@code anchor_url} JSON field; it must never carry the aggregate filter.
   */
  @Test
  void filtersLatestFailedVerdictInHavingRatherThanOuterWhereAlias() {
    responseBody = "";
    new ClickHouseFailedAnchorSource(client(), "preview").readFailedAnchors();

    String sql = lastQuery.get().replaceAll("\\s+", " ").trim();
    String groupedSource =
        "FROM sentry.metadata_anchor"
            + " WHERE anchor_url != ''"
            + " AND network = 'preview'"
            + " GROUP BY network, anchor_kind, subject_id, anchor_hash";
    String aggregateFilter =
        "HAVING argMax(hash_verified, updated_at) IN ('UNFETCHABLE','MISMATCH')";

    assertTrue(
        sql.contains(groupedSource + " " + aggregateFilter),
        "network-scoped latest-verdict filtering belongs after the grouped source");
    assertFalse(
        sql.contains("argMax(hash_verified, updated_at) AS hash_verified"),
        "do not expose the aggregate under the raw column name for an outer WHERE");
    assertFalse(
        sql.contains(") WHERE hash_verified"),
        "do not filter the argMax alias in an outer WHERE (ClickHouse Code 184)");
    assertTrue(
        sql.endsWith(aggregateFilter + ") FORMAT JSONEachRow"),
        "HAVING must close the grouped subquery immediately before JSONEachRow formatting");
  }
}
