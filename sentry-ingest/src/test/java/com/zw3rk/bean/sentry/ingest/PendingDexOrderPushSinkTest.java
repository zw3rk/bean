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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import com.zw3rk.bean.sentry.event.SentryEvent;
import com.zw3rk.bean.sentry.event.SentryPayload;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Pending DEX order push sink helpers and best-effort HTTP behavior. */
final class PendingDexOrderPushSinkTest {

  private HttpServer server;
  private final List<Recorded> requests = new CopyOnWriteArrayList<>();
  private volatile CountDownLatch coordinatorHit = new CountDownLatch(1);
  private volatile int coordinatorStatus = 200;
  private volatile byte[] coordinatorBody = new byte[] {0x01, 0x02, 0x03}; // malformed tx CBOR

  private record Recorded(String method, String path, String rawQuery, String auth, String body) {}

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
                  exchange.getRequestURI().getPath(),
                  exchange.getRequestURI().getRawQuery(),
                  exchange.getRequestHeaders().getFirst("Authorization"),
                  new String(body, StandardCharsets.UTF_8)));
          if (exchange.getRequestURI().getPath().startsWith("/v1/bodies/")) {
            exchange.sendResponseHeaders(coordinatorStatus, coordinatorBody.length);
            exchange.getResponseBody().write(coordinatorBody);
            coordinatorHit.countDown();
          } else {
            exchange.sendResponseHeaders(200, -1);
          }
          exchange.close();
        });
    server.start();
  }

  @AfterEach
  void stopServer() {
    server.stop(0);
  }

  private PendingDexOrderPushSink sink() {
    int port = server.getAddress().getPort();
    String url = "http://127.0.0.1:" + port;
    return new PendingDexOrderPushSink(url, url, "stream-token");
  }

  private static SentryEvent txBodyEvent(String rawObjectKey) {
    return new SentryEvent(
        SentryEvent.SCHEMA_VERSION,
        "ev-1",
        "s",
        "b",
        1,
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
        new SentryPayload.TxBodySeen(
            new byte[0],
            new byte[32],
            3,
            SentryPayload.VerifyStatus.UNKNOWN,
            rawObjectKey,
            "ok"));
  }

  @Test
  void keySuffixStripsRawPrefixForCoordinatorFetches() {
    assertEquals(
        "preview/tx/abcd", PendingDexOrderPushSink.keySuffix("raw/preview/tx/abcd"));
    assertEquals("preview/tx/abcd", PendingDexOrderPushSink.keySuffix("preview/tx/abcd"));
  }

  @Test
  void txBodySeenFetchesRawBodyFromCoordinatorSuffix() throws InterruptedException {
    try (PendingDexOrderPushSink sink = sink()) {
      sink.accept(txBodyEvent("raw/preview/tx/abcd"));

      assertTrue(coordinatorHit.await(5, TimeUnit.SECONDS), "coordinator body fetch happened");
      assertTrue(
          requests.stream()
              .anyMatch(r -> r.method().equals("GET") && r.path().equals("/v1/bodies/preview/tx/abcd")),
          requests.toString());
    }
  }

  @Test
  void non200CoordinatorBodyDoesNotPostPendingOrder() throws InterruptedException {
    coordinatorStatus = 404;
    try (PendingDexOrderPushSink sink = sink()) {
      sink.accept(txBodyEvent("raw/preview/tx/missing"));

      assertTrue(coordinatorHit.await(5, TimeUnit.SECONDS), "coordinator body fetch happened");
      assertNoHubPost();
    }
  }

  @Test
  void malformedFetchedBodyIsSwallowedAndDoesNotPostPendingOrder() throws InterruptedException {
    try (PendingDexOrderPushSink sink = sink()) {
      sink.accept(txBodyEvent("raw/preview/tx/bad-cbor"));

      assertTrue(coordinatorHit.await(5, TimeUnit.SECONDS), "coordinator body fetch happened");
      assertNoHubPost();
    }
  }

  @Test
  void blankRawObjectKeyTriggersNoFetch() throws InterruptedException {
    try (PendingDexOrderPushSink sink = sink()) {
      sink.accept(txBodyEvent(""));

      assertFalse(coordinatorHit.await(250, TimeUnit.MILLISECONDS), "blank key is ignored");
      assertEquals(0, requests.size(), "no HTTP request for a blank raw object key");
    }
  }

  private void assertNoHubPost() throws InterruptedException {
    Thread.sleep(250);
    assertFalse(
        requests.stream().anyMatch(r -> r.path().equals("/v1/stream/pending-order")),
        requests.toString());
  }
}
