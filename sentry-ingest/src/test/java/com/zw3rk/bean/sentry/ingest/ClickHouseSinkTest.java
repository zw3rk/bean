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
package com.zw3rk.bean.sentry.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import com.zw3rk.bean.sentry.event.SentryEvent;
import com.zw3rk.bean.sentry.event.SentryPayload;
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
 * {@link ClickHouseSink}: batches accepted events and inserts them on flush over the ClickHouse
 * HTTP interface.
 *
 * <ul>
 *   <li><b>Positive</b> — one {@code INSERT … FORMAT JSONEachRow} per flush, with the
 *       payload-as-JSON-string setting and the auth header; the buffer is cleared on success.
 *   <li><b>Negative</b> — a non-2xx response throws and <b>retains</b> the batch so the edge
 *       re-sends from its spool (idempotent via {@code ReplacingMergeTree} on {@code event_id}); an
 *       empty flush makes no request.
 * </ul>
 */
final class ClickHouseSinkTest {

  private HttpServer server;
  private final List<Recorded> requests = new CopyOnWriteArrayList<>();
  private final AtomicInteger responseCode = new AtomicInteger(200);

  private record Recorded(String method, String rawQuery, String chUser, String body) {}

  @BeforeEach
  void startServer() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          byte[] body = exchange.getRequestBody().readAllBytes();
          requests.add(
              new Recorded(
                  exchange.getRequestMethod(),
                  exchange.getRequestURI().getRawQuery(),
                  exchange.getRequestHeaders().getFirst("X-ClickHouse-User"),
                  new String(body, StandardCharsets.UTF_8)));
          exchange.sendResponseHeaders(responseCode.get(), -1);
          exchange.close();
        });
    server.start();
  }

  @AfterEach
  void stopServer() {
    server.stop(0);
  }

  private ClickHouseSink sink() {
    int port = server.getAddress().getPort();
    return new ClickHouseSink(
        HttpClient.newHttpClient(), "http://127.0.0.1:" + port, "sentry", "events", "default", "");
  }

  private static SentryEvent event(long seq) {
    byte[] id = new byte[32];
    id[31] = (byte) seq;
    return new SentryEvent(
        SentryEvent.SCHEMA_VERSION,
        "ev-" + seq,
        "s",
        "b",
        seq,
        1,
        1,
        0,
        "c",
        "h",
        "k",
        "preview",
        2L,
        "light-body",
        "v",
        new SentryPayload.TxIdSeen(id, 10, "n2n", true));
  }

  @Test
  void flushPostsOneInsertThenClears() {
    try (ClickHouseSink sink = sink()) {
      sink.accept(event(0));
      sink.accept(event(1));
      sink.flush();

      assertEquals(1, requests.size(), "one INSERT per flush");
      Recorded r = requests.get(0);
      assertEquals("POST", r.method());
      assertTrue(r.rawQuery().contains("INSERT"), "the query carries the INSERT");
      assertTrue(r.rawQuery().contains("JSONEachRow"), "FORMAT JSONEachRow");
      assertTrue(
          r.rawQuery().contains("input_format_json_read_objects_as_strings=1"),
          "payload nests as a JSON string");
      assertEquals("default", r.chUser(), "ClickHouse user header set");
      String[] lines = r.body().strip().split("\n");
      assertEquals(2, lines.length, "one JSON object per accepted event");
      assertTrue(r.body().contains("\"event_id\":\"ev-0\""), "first event present");
      assertTrue(r.body().contains("\"event_id\":\"ev-1\""), "second event present");

      // The buffer is cleared on success: a second flush with no new events makes no request.
      sink.flush();
      assertEquals(1, requests.size(), "empty flush is a no-op after a successful send");
    }
  }

  @Test
  void emptyFlushMakesNoRequest() {
    try (ClickHouseSink sink = sink()) {
      sink.flush();
      assertEquals(0, requests.size(), "nothing accepted ⇒ no insert");
    }
  }

  @Test
  void nonSuccessThrowsAndRetainsBatchForRetry() {
    responseCode.set(500);
    try (ClickHouseSink sink = sink()) {
      sink.accept(event(7));
      assertThrows(UncheckedIOException.class, sink::flush, "a 5xx must surface, not be swallowed");

      // The batch is retained — when ClickHouse recovers, the retry re-sends event 7.
      responseCode.set(200);
      sink.flush();
      Recorded ok = requests.get(requests.size() - 1);
      assertTrue(
          ok.body().contains("\"event_id\":\"ev-7\""), "the failed batch is re-sent, not lost");
    }
  }
}
