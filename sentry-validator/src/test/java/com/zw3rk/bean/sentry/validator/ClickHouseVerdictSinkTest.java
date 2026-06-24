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
package com.zw3rk.bean.sentry.validator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import com.zw3rk.bean.sentry.validator.DryRunValidator.Result;
import com.zw3rk.bean.sentry.validator.DryRunValidator.Verdict;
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
 * {@link ClickHouseVerdictSink}: one {@code INSERT … FORMAT JSONEachRow} per flush, durable only on
 * 2xx (a non-2xx retains the batch for retry), and an empty flush makes no request — the §5c
 * real-time path mirroring sentry-ingest's ClickHouseSink, against a JDK HttpServer stub.
 */
final class ClickHouseVerdictSinkTest {

  private HttpServer server;
  private final List<String> bodies = new CopyOnWriteArrayList<>();
  private final AtomicInteger status = new AtomicInteger(200);

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        ex -> {
          byte[] body = ex.getRequestBody().readAllBytes();
          bodies.add(new String(body, StandardCharsets.UTF_8));
          int code = status.get();
          ex.sendResponseHeaders(code, code == 200 ? 2 : 5);
          ex.getResponseBody()
              .write((code == 200 ? "ok" : "error").getBytes(StandardCharsets.UTF_8));
          ex.close();
        });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private ClickHouseVerdictSink sink() {
    int port = server.getAddress().getPort();
    return new ClickHouseVerdictSink(
        HttpClient.newHttpClient(),
        "http://127.0.0.1:" + port,
        "sentry",
        "tx_validation_result",
        "",
        "",
        "node-1");
  }

  private static Verdict v(String txId, Result result) {
    return new Verdict(
        "preview",
        txId,
        "tip",
        7,
        "pph",
        result,
        result == Result.REJECT ? "bad" : "",
        true,
        result == Result.REJECT ? DryRunValidator.REJECT_GENUINE : DryRunValidator.REJECT_NONE);
  }

  @Test
  void flushSendsOneInsertWithAllRowsThenClears() throws Exception {
    try (ClickHouseVerdictSink sink = sink()) {
      sink.write(v("aa", Result.ACCEPT));
      sink.write(v("bb", Result.REJECT));
      sink.flush();

      assertEquals(1, bodies.size(), "one INSERT per flush");
      String body = bodies.get(0);
      assertTrue(body.contains("\"tx_id\":\"aa\"") && body.contains("\"tx_id\":\"bb\""), body);
      assertTrue(body.contains("\"validator_node_id\":\"node-1\""), body);
      assertEquals(2, body.strip().split("\n").length, "one JSONEachRow line per verdict");

      sink.flush(); // buffer cleared after a successful send → no second request
      assertEquals(1, bodies.size());
    }
  }

  @Test
  void emptyFlushMakesNoRequest() throws Exception {
    try (ClickHouseVerdictSink sink = sink()) {
      sink.flush();
      assertEquals(0, bodies.size());
    }
  }

  @Test
  void nonTwoxxRetainsTheBatchForRetry() {
    status.set(500);
    ClickHouseVerdictSink sink = sink();
    sink.write(v("aa", Result.ACCEPT));
    assertThrows(UncheckedIOException.class, sink::flush, "a non-2xx must throw");

    status.set(200);
    sink.flush(); // the retained batch is re-sent and now succeeds
    assertEquals(2, bodies.size(), "the failed batch was retained + re-sent");
    assertTrue(bodies.get(1).contains("\"tx_id\":\"aa\""));
  }
}
