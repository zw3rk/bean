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
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import com.zw3rk.bean.sentry.event.SentryEvent;
import com.zw3rk.bean.sentry.event.SentryPayload;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link ChainHubPushSink}: a best-effort, fire-and-forget PUSH of each {@code block_header_seen}
 * sighting into the live-chain streaming hub.
 *
 * <ul>
 *   <li><b>Positive</b> — a {@code block_header_seen} event yields exactly one POST to {@code
 *       /v1/stream/ingest?network=<net>} with the {@code Authorization: Bearer <token>} header and a
 *       ChainBlockRow body carrying the right block_hash/block_no/pool_id and {@code sensors=1}.
 *   <li><b>Negative</b> — a non-block event (e.g. {@code tx_id_seen}) triggers no POST; and a hub
 *       error (5xx / dead endpoint) is swallowed — {@link ChainHubPushSink#accept} never throws.
 * </ul>
 *
 * <p>The push is asynchronous, so the positive test awaits a latch the stub server counts down on
 * receipt; the no-request assertions allow a brief settle window before asserting nothing arrived.
 */
final class ChainHubPushSinkTest {

  private static final String TOKEN = "stream-ingest-secret";

  private HttpServer server;
  private final List<Recorded> requests = new CopyOnWriteArrayList<>();
  private final AtomicInteger responseCode = new AtomicInteger(200);
  private volatile CountDownLatch received = new CountDownLatch(1);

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
          exchange.sendResponseHeaders(responseCode.get(), -1);
          exchange.close();
          received.countDown();
        });
    server.start();
  }

  @AfterEach
  void stopServer() {
    server.stop(0);
  }

  private ChainHubPushSink sink() {
    int port = server.getAddress().getPort();
    return new ChainHubPushSink(HttpClient.newHttpClient(), "http://127.0.0.1:" + port, TOKEN);
  }

  /** A block_header_seen event with a known issuer (→ pool_id), block_no and observe time. */
  private static SentryEvent headerEvent(String network, long blockNo, long firstSeenNs) {
    byte[] blockHash = bytes(0xAB, 32);
    byte[] prevHash = bytes(0xCD, 32);
    byte[] bodyHash = bytes(0xEF, 32);
    byte[] issuer = bytes(0x42, 28); // a 28-byte (Blake2b-224) pool/vkey hash
    SentryPayload payload =
        new SentryPayload.BlockHeaderSeen(blockHash, prevHash, 999L, blockNo, bodyHash, issuer, 16427L, 0, 0);
    return event(network, firstSeenNs, payload);
  }

  /** A non-block event — must not be pushed. */
  private static SentryEvent txEvent(String network) {
    return event(network, 1L, new SentryPayload.TxIdSeen(bytes(0x01, 32), 10, "n2n", true));
  }

  private static SentryEvent event(String network, long firstSeenNs, SentryPayload payload) {
    return new SentryEvent(
        SentryEvent.SCHEMA_VERSION,
        "ev-1",
        "s",
        "b",
        1,
        firstSeenNs,
        1,
        0,
        "c",
        "h",
        "k",
        network,
        2L,
        "light-body",
        "v",
        payload);
  }

  private static byte[] bytes(int fill, int len) {
    byte[] a = new byte[len];
    java.util.Arrays.fill(a, (byte) fill);
    return a;
  }

  @Test
  void blockHeaderSeenPostsOneRowToTheHub() throws InterruptedException {
    long firstSeenNs = 1_700_000_000_123_456_789L;
    try (ChainHubPushSink sink = sink()) {
      sink.accept(headerEvent("preview", 4_393_074L, firstSeenNs));
      assertTrue(received.await(5, TimeUnit.SECONDS), "the async push reaches the hub");

      assertEquals(1, requests.size(), "exactly one POST per header sighting");
      Recorded r = requests.get(0);
      assertEquals("POST", r.method());
      assertEquals("/v1/stream/ingest", r.path(), "the hub ingest path");
      assertEquals("network=preview", r.rawQuery(), "network is the query param");
      assertEquals("Bearer " + TOKEN, r.auth(), "the bearer token rides the Authorization header");

      String body = r.body();
      assertTrue(
          body.contains("\"block_hash\":\"" + HexFormat.of().formatHex(bytes(0xAB, 32)) + "\""),
          "block_hash is lower-case hex of the header hash");
      assertTrue(body.contains("\"block_no\":4393074"), "block_no carried through");
      assertTrue(
          body.contains("\"pool_id\":\"" + HexFormat.of().formatHex(bytes(0x42, 28)) + "\""),
          "pool_id is the issuer_vkey_hash (hex)");
      assertTrue(body.contains("\"sensors\":1"), "one sensor's first sighting");
      assertTrue(body.contains("\"body_size\":16427"), "block_body_size carried to the hub (→ fullness)");
      assertTrue(
          body.contains("\"first_seen_ns\":\"" + firstSeenNs + "\""),
          "first_seen_ns is the event's observe time, as a string");
    }
  }

  @Test
  void nonBlockEventTriggersNoPush() throws InterruptedException {
    try (ChainHubPushSink sink = sink()) {
      sink.accept(txEvent("preview"));
      // No request is expected; give the async machinery a brief window to (not) fire.
      assertFalse(
          received.await(500, TimeUnit.MILLISECONDS), "a tx_id_seen event must not be pushed");
      assertEquals(0, requests.size(), "no POST for a non-block event");
    }
  }

  @Test
  void hubErrorIsSwallowedAndAcceptNeverThrows() throws InterruptedException {
    responseCode.set(500);
    try (ChainHubPushSink sink = sink()) {
      // A 5xx from the hub must not surface — accept is best-effort and never throws.
      assertDoesNotThrow(() -> sink.accept(headerEvent("preview", 1L, 7L)));
      assertTrue(received.await(5, TimeUnit.SECONDS), "the request still reached the (failing) hub");
      // The error is swallowed by the async exceptionally-handler; nothing leaks to the caller.
    }
  }

  @Test
  void deadEndpointIsSwallowed() {
    // Point at a closed port: the async send fails its future, which the sink swallows.
    int closedPort = server.getAddress().getPort();
    server.stop(0);
    ChainHubPushSink sink =
        new ChainHubPushSink(HttpClient.newHttpClient(), "http://127.0.0.1:" + closedPort, TOKEN);
    try {
      assertDoesNotThrow(() -> sink.accept(headerEvent("preview", 2L, 9L)), "transport error swallowed");
    } finally {
      sink.close();
    }
  }
}
