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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link ClickHouseAnchorSink}: batches archive rows and inserts them into {@code metadata_anchor}
 * on flush. Positive — one {@code INSERT … FORMAT JSONEachRow} per flush, buffer cleared. Negative
 * — a non-2xx throws and retains the batch (idempotent retry); an empty flush makes no request.
 */
final class ClickHouseAnchorSinkTest {

  private HttpServer server;
  private final List<Recorded> requests = new CopyOnWriteArrayList<>();
  private final AtomicInteger responseCode = new AtomicInteger(200);

  private record Recorded(String method, String rawQuery, String body) {}

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          byte[] body = exchange.getRequestBody().readAllBytes();
          requests.add(
              new Recorded(
                  exchange.getRequestMethod(),
                  exchange.getRequestURI().getRawQuery(),
                  new String(body, StandardCharsets.UTF_8)));
          exchange.sendResponseHeaders(responseCode.get(), -1);
          exchange.close();
        });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private ClickHouseAnchorSink sink() {
    int port = server.getAddress().getPort();
    return new ClickHouseAnchorSink(
        HttpClient.newHttpClient(), "http://127.0.0.1:" + port, "sentry", "", "");
  }

  private static MetadataArchive.ArchiveRow row(String subject) {
    return new MetadataArchive.ArchiveRow(
        "preview",
        "pool",
        subject,
        "https://x/meta",
        "deadbeef",
        "raw/preview/meta/deadbeef",
        "OK",
        "NONE",
        200,
        "https://x/meta",
        "BEAN",
        "BEAN Pool",
        "",
        100L,
        100L,
        100L);
  }

  @Test
  void flushPostsOneInsertThenClears() {
    try (ClickHouseAnchorSink sink = sink()) {
      sink.accept(row("a"));
      sink.accept(row("b"));
      sink.flush();

      assertEquals(1, requests.size(), "one INSERT per flush");
      Recorded r = requests.get(0);
      assertEquals("POST", r.method());
      assertTrue(r.rawQuery().contains("INSERT"), "the query carries the INSERT");
      assertTrue(r.rawQuery().contains("metadata_anchor"), "into the metadata_anchor table");
      assertTrue(r.rawQuery().contains("JSONEachRow"), "FORMAT JSONEachRow");
      assertTrue(
          r.rawQuery().contains("input_format_json_read_objects_as_strings=1"),
          "payload-as-JSON-string setting");
      assertEquals(2, r.body().strip().split("\n").length, "one JSON object per accepted row");

      sink.flush();
      assertEquals(1, requests.size(), "empty flush is a no-op after a successful send");
    }
  }

  @Test
  void emptyFlushMakesNoRequest() {
    try (ClickHouseAnchorSink sink = sink()) {
      sink.flush();
      assertEquals(0, requests.size());
    }
  }

  @Test
  void nonSuccessThrowsAndRetainsBatch() {
    responseCode.set(500);
    try (ClickHouseAnchorSink sink = sink()) {
      sink.accept(row("retry-me"));
      assertThrows(UncheckedIOException.class, sink::flush, "a 5xx must surface, not be swallowed");

      responseCode.set(200);
      sink.flush();
      Recorded ok = requests.get(requests.size() - 1);
      assertTrue(ok.body().contains("\"subject_id\":\"retry-me\""), "the failed batch is re-sent");
    }
  }
}
