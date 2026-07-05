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
 * Progress sinks: an in-memory queryable status holder and the ClickHouse {@code backfill_progress}
 * upsert.
 */
final class BackfillProgressSinkTest {

  private HttpServer server;
  private final List<String> inserts = new CopyOnWriteArrayList<>();
  private final List<String> bodies = new CopyOnWriteArrayList<>();

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          byte[] body = exchange.getRequestBody().readAllBytes();
          bodies.add(new String(body, StandardCharsets.UTF_8));
          String raw = exchange.getRequestURI().getRawQuery();
          for (String kv : (raw == null ? "" : raw).split("&")) {
            if (kv.startsWith("query=")) {
              inserts.add(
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

  private static BackfillProgress progress(String job, BackfillState state, long done) {
    return BackfillProgress.compute(job, "preview", state, done, 100, 100, 1.0, "", 0L, done);
  }

  @Test
  void inMemorySinkKeepsTheLatestPerJobQueryable() {
    InMemoryBackfillProgressSink sink = new InMemoryBackfillProgressSink();
    sink.publish(progress("a", BackfillState.RUNNING, 10));
    sink.publish(progress("a", BackfillState.RUNNING, 50));
    sink.publish(progress("b", BackfillState.DONE, 100));

    assertEquals(
        50, sink.latest("a").orElseThrow().blocksDone(), "the latest snapshot per job wins");
    assertEquals(BackfillState.DONE, sink.latest("b").orElseThrow().state());
    assertEquals(2, sink.all().size(), "one entry per distinct job");
    assertTrue(sink.latest("missing").isEmpty());
  }

  @Test
  void clickHouseSinkUpsertsIntoBackfillProgress() {
    int port = server.getAddress().getPort();
    ClickHouseClient client =
        new ClickHouseClient(
            HttpClient.newHttpClient(), "http://127.0.0.1:" + port, "sentry", "", "");
    try (ClickHouseBackfillProgressSink sink = new ClickHouseBackfillProgressSink(client)) {
      sink.publish(progress("protocol-version", BackfillState.RUNNING, 42));
    }

    assertEquals(1, inserts.size());
    assertTrue(inserts.get(0).contains("INSERT INTO sentry.backfill_progress"), inserts.toString());
    assertTrue(
        bodies.get(0).contains("\"job\":\"protocol-version\""),
        "the row carries the job status: " + bodies);
    assertTrue(bodies.get(0).contains("\"blocks_done\":42"), bodies.toString());
  }
}
