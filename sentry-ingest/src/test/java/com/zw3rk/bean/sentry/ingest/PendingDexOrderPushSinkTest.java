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
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.sentry.event.SentryEvent;
import com.zw3rk.bean.sentry.event.SentryPayload;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Pending DEX order push sink helpers and best-effort HTTP behavior. */
final class PendingDexOrderPushSinkTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final String MINSWAP_V1_ORDER_ADDRESS =
      "addr1zxn9efv2f6w82hagxqtn62ju4m293tqvw0uhmdl64ch8uw6j2c79gy9l76sdg0xwhd7r0c0kna0tycz4y5s6mlenh8pq6s3z70";
  private static final String MINSWAP_V2_ORDER_ADDRESS =
      "addr1w8p79rpkcdz8x9d6tft0x0dx5mwuzac2sa4gm8cvkw5hcnqst2ctf";
  private static final byte[] MINSWAP_V2_AUTHEN_POLICY =
      HEX.parseHex("f5808c2c990d86da54bfc97d89cee6efa20cd8461616359478d96b4c");
  private static final byte[] MINSWAP_V2_POOL_ID =
      HEX.parseHex("544188bb0cef476d81426abade5275c24d93e2a6fc33903617edc571baf9bd1a");
  private static final byte[] MINSWAP_V2_OFFER_POLICY =
      HEX.parseHex("b3ba7e8d2e3fa5246d8389ec69470236b8de44fa1aa0dc42a40cfde0");
  private static final byte[] MINSWAP_V2_OFFER_NAME = HEX.parseHex("457468657265756d");
  private static final long MINSWAP_V2_OFFER_AMOUNT = 1_155_755_147_264L;
  private static final long MINSWAP_V2_MINIMUM_RECEIVE = 94_852_714L;
  private static final byte[] MINSWAP_V2_INLINE_DATUM =
      HEX.parseHex(
          "d8799fd8799f581cbf5388668cee5e24dbfd049ad09817c2e84319f4e560d724669353b1ffd8799fd8799f581cbf5388668cee5e24dbfd049ad09817c2e84319f4e560d724669353b1ffd8799fd8799fd8799f581ce6c3ad32fd94027c79fe3de516503ee17ebc012e08b75ca2eafa683fffffffffd87980d8799fd8799f581cbf5388668cee5e24dbfd049ad09817c2e84319f4e560d724669353b1ffd8799fd8799fd8799f581ce6c3ad32fd94027c79fe3de516503ee17ebc012e08b75ca2eafa683fffffffffd87980d8799f581cf5808c2c990d86da54bfc97d89cee6efa20cd8461616359478d96b4c5820544188bb0cef476d81426abade5275c24d93e2a6fc33903617edc571baf9bd1affd8799fd87980d8799f1b0000010d18600000ff1a05a7566ad87980ff1a000aae60d87a80ff");
  private static final byte[] TOKEN_POLICY =
      HEX.parseHex("25c5de5f5b28607394d9b7196305a7a06d116b530621b3c63dc9c7d2");
  private static final byte[] TOKEN_NAME = "TOKEN".getBytes(StandardCharsets.UTF_8);
  private static final BigInteger BATCHER_FEE = BigInteger.valueOf(2_000_000L);
  private static final BigInteger DEPOSIT_ADA = BigInteger.valueOf(2_000_000L);
  private static final SundaeOrderFixture SUNDAE_NIGHT_USDM =
      loadSundaeOrderFixture("/dex/sundae-v3/orders/swap-night-usdm-11cc.properties");

  private HttpServer server;
  private final List<Recorded> requests = new CopyOnWriteArrayList<>();
  private volatile CountDownLatch coordinatorHit = new CountDownLatch(1);
  private volatile CountDownLatch hubHit = new CountDownLatch(1);
  private volatile int coordinatorStatus = 200;
  private volatile byte[] coordinatorBody = new byte[] {0x01, 0x02, 0x03}; // malformed tx CBOR
  private volatile int poolPairsStatus = 200;
  private volatile String poolPairsBody = minswapV2PoolPairsSnapshot();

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
          if (exchange.getRequestURI().getPath().equals("/dex/minswap-v2/pool-pairs")) {
            byte[] response = poolPairsBody.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(poolPairsStatus, response.length);
            exchange.getResponseBody().write(response);
          } else if (exchange.getRequestURI().getPath().startsWith("/v1/bodies/")) {
            exchange.sendResponseHeaders(coordinatorStatus, coordinatorBody.length);
            exchange.getResponseBody().write(coordinatorBody);
            coordinatorHit.countDown();
          } else {
            if (exchange.getRequestURI().getPath().equals("/v1/stream/pending-order")) {
              hubHit.countDown();
            }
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
    return txBodyEvent("preview", new byte[0], rawObjectKey);
  }

  private static SentryEvent txBodyEvent(String network, String txIdHex, String rawObjectKey) {
    return txBodyEvent(network, HEX.parseHex(txIdHex), rawObjectKey);
  }

  private static SentryEvent txBodyEvent(String network, byte[] txId, String rawObjectKey) {
    return txBodyEvent(network, txId, rawObjectKey, 1L);
  }

  private static SentryEvent txBodyEvent(
      String network, String txIdHex, String rawObjectKey, long observedAtUnixNanos) {
    return txBodyEvent(network, HEX.parseHex(txIdHex), rawObjectKey, observedAtUnixNanos);
  }

  private static SentryEvent txBodyEvent(
      String network, byte[] txId, String rawObjectKey, long observedAtUnixNanos) {
    return new SentryEvent(
        SentryEvent.SCHEMA_VERSION,
        "ev-1",
        "s",
        "b",
        1,
        observedAtUnixNanos,
        1,
        0,
        "c",
        "h",
        "k",
        network,
        2L,
        "light-body",
        "v",
        new SentryPayload.TxBodySeen(
            txId, new byte[32], 3, SentryPayload.VerifyStatus.UNKNOWN, rawObjectKey, "ok"));
  }

  @Test
  void keySuffixAcceptsOnlyStrictRawBodyKeys() {
    String id = "ab".repeat(32);
    assertEquals(
        Optional.of("preview/tx/" + id), PendingDexOrderPushSink.keySuffix("raw/preview/tx/" + id));
    assertEquals(Optional.empty(), PendingDexOrderPushSink.keySuffix("raw/preview/tx/abcd"));
    assertEquals(Optional.empty(), PendingDexOrderPushSink.keySuffix("preview/tx/" + id));
  }

  @Test
  void txBodySeenFetchesRawBodyFromCoordinatorSuffix() throws InterruptedException {
    String id = "01".repeat(32);
    try (PendingDexOrderPushSink sink = sink()) {
      sink.accept(txBodyEvent("raw/preview/tx/" + id));

      assertTrue(coordinatorHit.await(5, TimeUnit.SECONDS), "coordinator body fetch happened");
      assertTrue(
          requests.stream()
              .anyMatch(
                  r -> r.method().equals("GET") && r.path().equals("/v1/bodies/preview/tx/" + id)),
          requests.toString());
    }
  }

  @Test
  void non200CoordinatorBodyDoesNotPostPendingOrder() throws InterruptedException {
    coordinatorStatus = 404;
    String id = "02".repeat(32);
    try (PendingDexOrderPushSink sink = sink()) {
      sink.accept(txBodyEvent("raw/preview/tx/" + id));

      assertTrue(coordinatorHit.await(5, TimeUnit.SECONDS), "coordinator body fetch happened");
      assertNoHubPost();
    }
  }

  @Test
  void malformedFetchedBodyIsSwallowedAndDoesNotPostPendingOrder() throws InterruptedException {
    String id = "03".repeat(32);
    try (PendingDexOrderPushSink sink = sink()) {
      sink.accept(txBodyEvent("raw/preview/tx/" + id));

      assertTrue(coordinatorHit.await(5, TimeUnit.SECONDS), "coordinator body fetch happened");
      assertNoHubPost();
    }
  }

  @Test
  void productionSinkLinksOnlyOwnerNeutralLedgerProjectionTypes() throws IOException {
    String classResource =
        "/" + PendingDexOrderPushSink.class.getName().replace('.', '/') + ".class";
    String classBytes;
    try (InputStream in = PendingDexOrderPushSink.class.getResourceAsStream(classResource)) {
      if (in == null) {
        throw new IllegalStateException("missing class resource " + classResource);
      }
      classBytes = new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
    }

    assertTrue(
        classBytes.contains("com/zw3rk/bean/ledger/conway/api/LedgerIndexingProjection"),
        "sink must consume the owner-neutral indexing projection");
    assertFalse(
        classBytes.contains("com/zw3rk/bean/ledger/conway/ConwayTx"),
        "sink must not link the Conway transaction decoder");
    assertFalse(
        classBytes.contains("com/zw3rk/bean/ledger/conway/Transaction"),
        "sink must not link raw Transaction/Input/Output/Value/OutputDatum types");
  }

  @Test
  void fetchedBodyWithMismatchedAnnouncedTxIdDoesNotPostPendingOrder() throws InterruptedException {
    coordinatorBody = minswapV1OrderTransaction();
    String announcedTxId = HEX.formatHex(filled(32, 0x7e));

    try (PendingDexOrderPushSink sink = sink()) {
      sink.accept(txBodyEvent("mainnet", announcedTxId, "raw/mainnet/tx/" + announcedTxId));

      assertTrue(coordinatorHit.await(5, TimeUnit.SECONDS), "coordinator body fetch happened");
      assertNoHubPost();
    }
  }

  @Test
  void fetchedEncodedMinswapV1OrderPostsPendingOrderWithDecodedIntent()
      throws InterruptedException {
    coordinatorBody = minswapV1OrderTransaction();
    String txId =
        HEX.formatHex(ConwayTx.txId(ConwayTx.decodeTransaction(coordinatorBody).rawBody()));
    String rawObjectKey = "raw/mainnet/tx/" + txId;

    try (PendingDexOrderPushSink sink = sink()) {
      sink.accept(txBodyEvent("mainnet", txId, rawObjectKey, 1_782_691_200_123_456_789L));

      assertTrue(coordinatorHit.await(5, TimeUnit.SECONDS), "coordinator body fetch happened");
      assertTrue(hubHit.await(5, TimeUnit.SECONDS), "pending-order push happened");
    }

    Recorded post =
        requests.stream()
            .filter(r -> r.path().equals("/v1/stream/pending-order"))
            .findFirst()
            .orElseThrow();
    assertEquals("POST", post.method());
    assertEquals("network=mainnet", post.rawQuery());
    assertEquals("Bearer stream-token", post.auth());
    assertTrue(post.body().contains("\"network\":\"mainnet\""), post.body());
    assertTrue(post.body().contains("\"status\":\"pending\""), post.body());
    assertTrue(post.body().contains("\"dex\":\"MINSWAP_V1\""), post.body());
    assertTrue(post.body().contains("\"tx_id\":\"" + txId + "\""), post.body());
    assertTrue(post.body().contains("\"output_index\":0"), post.body());
    assertTrue(
        post.body().contains("\"last_seen\":\"2026-06-29T00:00:00.123456789Z\""), post.body());
    assertTrue(post.body().contains("\"intent\":{"), post.body());
    assertTrue(
        post.body().contains("\"offer\":{\"asset\":\"lovelace\",\"amount\":\"5000000\"}"),
        post.body());
    assertTrue(
        post.body()
            .contains(
                "\"minimum_receive\":{\"asset\":\""
                    + HEX.formatHex(TOKEN_POLICY)
                    + "."
                    + HEX.formatHex(TOKEN_NAME)
                    + "\",\"amount\":\"1234\"}"),
        post.body());
  }

  @Test
  void validDijkstraOrderBodyIsNotSilentlyDropped() throws InterruptedException {
    byte[] conway = minswapV1OrderTransaction();
    ConwayTx.DecodedTransaction decoded = ConwayTx.decodeTransaction(conway);
    coordinatorBody = dijkstraStandaloneTransaction(decoded.rawBody());
    String txId = HEX.formatHex(ConwayTx.txId(decoded.rawBody()));

    try (PendingDexOrderPushSink sink = sink()) {
      sink.accept(txBodyEvent("mainnet", txId, "raw/mainnet/tx/" + txId));

      assertTrue(coordinatorHit.await(5, TimeUnit.SECONDS), "Dijkstra body fetch happened");
      assertTrue(hubHit.await(5, TimeUnit.SECONDS), "Dijkstra pending order was not dropped");
    }

    Recorded post =
        requests.stream()
            .filter(r -> r.path().equals("/v1/stream/pending-order"))
            .findFirst()
            .orElseThrow();
    assertTrue(post.body().contains("\"status\":\"pending\""), post.body());
    assertTrue(post.body().contains("\"tx_id\":\"" + txId + "\""), post.body());
  }

  @Test
  void datumHashAndAbsentDatumStayVisibleWithoutInlineIntent() throws InterruptedException {
    try (PendingDexOrderPushSink sink = sink()) {
      for (byte[] transaction :
          List.of(
              minswapV1OrderTransactionWithDatumHash(), minswapV1OrderTransactionWithoutDatum())) {
        requests.clear();
        coordinatorHit = new CountDownLatch(1);
        hubHit = new CountDownLatch(1);
        coordinatorBody = transaction;
        String txId =
            HEX.formatHex(ConwayTx.txId(ConwayTx.decodeTransaction(transaction).rawBody()));

        sink.accept(txBodyEvent("mainnet", txId, "raw/mainnet/tx/" + txId));

        assertTrue(coordinatorHit.await(5, TimeUnit.SECONDS), "coordinator body fetch happened");
        assertTrue(hubHit.await(5, TimeUnit.SECONDS), "address-matched order stays visible");
        Recorded post =
            requests.stream()
                .filter(r -> r.path().equals("/v1/stream/pending-order"))
                .findFirst()
                .orElseThrow();
        assertTrue(post.body().contains("\"status\":\"pending\""), post.body());
        assertTrue(post.body().contains("\"tx_id\":\"" + txId + "\""), post.body());
        assertFalse(post.body().contains("\"intent\""), post.body());
      }
    }
  }

  @Test
  void duplicateFetchedOrderBodyPostsPendingOrderOnlyOnce() throws InterruptedException {
    coordinatorBody = minswapV1OrderTransaction();
    String txId =
        HEX.formatHex(ConwayTx.txId(ConwayTx.decodeTransaction(coordinatorBody).rawBody()));
    String rawObjectKey = "raw/mainnet/tx/" + txId;

    try (PendingDexOrderPushSink sink = sink()) {
      sink.accept(txBodyEvent("mainnet", txId, rawObjectKey));

      assertTrue(coordinatorHit.await(5, TimeUnit.SECONDS), "first coordinator fetch happened");
      assertTrue(hubHit.await(5, TimeUnit.SECONDS), "first pending-order push happened");

      coordinatorHit = new CountDownLatch(1);
      hubHit = new CountDownLatch(1);
      sink.accept(txBodyEvent("mainnet", txId, rawObjectKey));

      assertTrue(coordinatorHit.await(5, TimeUnit.SECONDS), "second coordinator fetch happened");
      assertHubPostCount(1);
    }
  }

  @Test
  void laterFetchedBodySpendingPendingOrderPostsFilledOrder() throws InterruptedException {
    byte[] pendingTx = minswapV1OrderTransaction();
    String pendingTxId =
        HEX.formatHex(ConwayTx.txId(ConwayTx.decodeTransaction(pendingTx).rawBody()));
    coordinatorBody = pendingTx;

    try (PendingDexOrderPushSink sink = sink()) {
      sink.accept(
          txBodyEvent(
              "mainnet", pendingTxId, "raw/mainnet/tx/" + pendingTxId, 1_782_691_200_000_000_000L));

      assertTrue(coordinatorHit.await(5, TimeUnit.SECONDS), "coordinator fetch for pending tx");
      assertTrue(hubHit.await(5, TimeUnit.SECONDS), "pending-order push happened");

      coordinatorHit = new CountDownLatch(1);
      hubHit = new CountDownLatch(1);
      coordinatorBody = spendingTransaction(pendingTxId, 0);
      String spendingTxId =
          HEX.formatHex(ConwayTx.txId(ConwayTx.decodeTransaction(coordinatorBody).rawBody()));

      sink.accept(
          txBodyEvent(
              "mainnet",
              spendingTxId,
              "raw/mainnet/tx/" + spendingTxId,
              1_782_691_201_000_000_000L));

      assertTrue(coordinatorHit.await(5, TimeUnit.SECONDS), "coordinator fetch for spending tx");
      assertTrue(hubHit.await(5, TimeUnit.SECONDS), "filled-order push happened");
    }

    List<Recorded> posts =
        requests.stream().filter(r -> r.path().equals("/v1/stream/pending-order")).toList();
    assertEquals(2, posts.size(), posts.toString());
    assertTrue(posts.get(0).body().contains("\"status\":\"pending\""), posts.get(0).body());
    assertTrue(
        posts.get(0).body().contains("\"last_seen\":\"2026-06-29T00:00:00Z\""),
        posts.get(0).body());
    Recorded filled = posts.get(1);
    assertEquals("POST", filled.method());
    assertEquals("network=mainnet", filled.rawQuery());
    assertEquals("Bearer stream-token", filled.auth());
    assertTrue(filled.body().contains("\"status\":\"filled\""), filled.body());
    assertTrue(filled.body().contains("\"tx_id\":\"" + pendingTxId + "\""), filled.body());
    assertTrue(filled.body().contains("\"output_index\":0"), filled.body());
    assertTrue(filled.body().contains("\"last_seen\":\"2026-06-29T00:00:01Z\""), filled.body());
    assertTrue(
        filled.body().contains("\"minimum_receive\":{\"asset\":\"" + HEX.formatHex(TOKEN_POLICY)),
        filled.body());
  }

  @Test
  void spendingBodyOnDifferentNetworkDoesNotFillPendingOrder() throws InterruptedException {
    byte[] pendingTx = minswapV1OrderTransaction();
    String pendingTxId =
        HEX.formatHex(ConwayTx.txId(ConwayTx.decodeTransaction(pendingTx).rawBody()));
    coordinatorBody = pendingTx;

    try (PendingDexOrderPushSink sink = sink()) {
      sink.accept(txBodyEvent("mainnet", pendingTxId, "raw/mainnet/tx/" + pendingTxId));

      assertTrue(coordinatorHit.await(5, TimeUnit.SECONDS), "coordinator fetch for pending tx");
      assertTrue(hubHit.await(5, TimeUnit.SECONDS), "pending-order push happened");

      coordinatorHit = new CountDownLatch(1);
      hubHit = new CountDownLatch(1);
      coordinatorBody = spendingTransaction(pendingTxId, 0);
      String spendingTxId =
          HEX.formatHex(ConwayTx.txId(ConwayTx.decodeTransaction(coordinatorBody).rawBody()));

      sink.accept(txBodyEvent("preview", spendingTxId, "raw/preview/tx/" + spendingTxId));

      assertTrue(
          coordinatorHit.await(5, TimeUnit.SECONDS), "coordinator fetch for preview spending tx");
      assertFalse(
          hubHit.await(250, TimeUnit.MILLISECONDS), "cross-network spending tx must not fill");
    }

    List<Recorded> posts =
        requests.stream().filter(r -> r.path().equals("/v1/stream/pending-order")).toList();
    assertEquals(1, posts.size(), posts.toString());
    Recorded pending = posts.getFirst();
    assertEquals("network=mainnet", pending.rawQuery());
    assertTrue(pending.body().contains("\"network\":\"mainnet\""), pending.body());
    assertTrue(pending.body().contains("\"status\":\"pending\""), pending.body());
    assertTrue(pending.body().contains("\"tx_id\":\"" + pendingTxId + "\""), pending.body());
  }

  @Test
  void spendingBodyBeforeOrderBodyStillPostsFilledOrder() throws InterruptedException {
    byte[] pendingTx = minswapV1OrderTransaction();
    String pendingTxId =
        HEX.formatHex(ConwayTx.txId(ConwayTx.decodeTransaction(pendingTx).rawBody()));
    byte[] spendingTx = spendingTransaction(pendingTxId, 0);
    String spendingTxId =
        HEX.formatHex(ConwayTx.txId(ConwayTx.decodeTransaction(spendingTx).rawBody()));
    coordinatorBody = spendingTx;

    try (PendingDexOrderPushSink sink = sink()) {
      sink.accept(
          txBodyEvent(
              "mainnet",
              spendingTxId,
              "raw/mainnet/tx/" + spendingTxId,
              1_782_691_202_000_000_000L));

      assertTrue(coordinatorHit.await(5, TimeUnit.SECONDS), "coordinator fetch for spending tx");
      assertNoHubPost();

      coordinatorHit = new CountDownLatch(1);
      hubHit = new CountDownLatch(2);
      coordinatorBody = pendingTx;
      sink.accept(
          txBodyEvent(
              "mainnet", pendingTxId, "raw/mainnet/tx/" + pendingTxId, 1_782_691_203_000_000_000L));

      assertTrue(coordinatorHit.await(5, TimeUnit.SECONDS), "coordinator fetch for pending tx");
      assertTrue(hubHit.await(5, TimeUnit.SECONDS), "pending and filled pushes happened");
    }

    List<Recorded> posts =
        requests.stream().filter(r -> r.path().equals("/v1/stream/pending-order")).toList();
    assertEquals(2, posts.size(), posts.toString());
    Recorded pending =
        posts.stream()
            .filter(p -> p.body().contains("\"status\":\"pending\""))
            .findFirst()
            .orElseThrow();
    Recorded filled =
        posts.stream()
            .filter(p -> p.body().contains("\"status\":\"filled\""))
            .findFirst()
            .orElseThrow();
    assertTrue(pending.body().contains("\"last_seen\":\"2026-06-29T00:00:03Z\""), pending.body());
    assertTrue(filled.body().contains("\"last_seen\":\"2026-06-29T00:00:02Z\""), filled.body());
    for (Recorded post : posts) {
      assertEquals("network=mainnet", post.rawQuery());
      assertTrue(post.body().contains("\"tx_id\":\"" + pendingTxId + "\""), post.body());
      assertTrue(post.body().contains("\"output_index\":0"), post.body());
      assertTrue(post.body().contains("\"intent\":{"), post.body());
    }
  }

  @Test
  void defaultMainnetRegistryPostsSundaePendingAndFilledOrdersFromRealDatumFixture()
      throws InterruptedException {
    byte[] pendingTx = sundaeOrderTransaction(SUNDAE_NIGHT_USDM);
    String pendingTxId =
        HEX.formatHex(ConwayTx.txId(ConwayTx.decodeTransaction(pendingTx).rawBody()));
    coordinatorBody = pendingTx;

    try (PendingDexOrderPushSink sink = sink()) {
      sink.accept(txBodyEvent("mainnet", pendingTxId, "raw/mainnet/tx/" + pendingTxId));

      assertTrue(coordinatorHit.await(5, TimeUnit.SECONDS), "coordinator fetch for Sundae order");
      assertTrue(hubHit.await(5, TimeUnit.SECONDS), "Sundae pending-order push happened");

      coordinatorHit = new CountDownLatch(1);
      hubHit = new CountDownLatch(1);
      coordinatorBody = spendingTransaction(pendingTxId, 0);
      String spendingTxId =
          HEX.formatHex(ConwayTx.txId(ConwayTx.decodeTransaction(coordinatorBody).rawBody()));

      sink.accept(txBodyEvent("mainnet", spendingTxId, "raw/mainnet/tx/" + spendingTxId));

      assertTrue(coordinatorHit.await(5, TimeUnit.SECONDS), "coordinator fetch for spending tx");
      assertTrue(hubHit.await(5, TimeUnit.SECONDS), "Sundae filled-order push happened");
    }

    List<Recorded> posts =
        requests.stream().filter(r -> r.path().equals("/v1/stream/pending-order")).toList();
    assertEquals(2, posts.size(), posts.toString());
    assertSundaeOrderPost(posts.get(0), "pending", pendingTxId);
    assertSundaeOrderPost(posts.get(1), "filled", pendingTxId);
  }

  @Test
  void cachedMinswapV2PoolPairsResolvePendingOrderIntent() throws InterruptedException {
    coordinatorBody = minswapV2OrderTransaction();
    String txId =
        HEX.formatHex(ConwayTx.txId(ConwayTx.decodeTransaction(coordinatorBody).rawBody()));
    String url = "http://127.0.0.1:" + server.getAddress().getPort();
    CachedMinswapV2PoolPairResolver resolver =
        new CachedMinswapV2PoolPairResolver(
            url + "/dex/minswap-v2/pool-pairs", Duration.ofMinutes(1), Duration.ofMinutes(5));
    assertTrue(resolver.refreshNow(), "pool-pairs cache refresh");

    try (PendingDexOrderPushSink sink =
        new PendingDexOrderPushSink(url, url, "stream-token", resolver)) {
      sink.accept(txBodyEvent("mainnet", txId, "raw/mainnet/tx/" + txId));

      assertTrue(coordinatorHit.await(5, TimeUnit.SECONDS), "coordinator fetch happened");
      assertTrue(hubHit.await(5, TimeUnit.SECONDS), "pending-order push happened");
    }

    Recorded post =
        requests.stream()
            .filter(r -> r.path().equals("/v1/stream/pending-order"))
            .findFirst()
            .orElseThrow();
    assertTrue(post.body().contains("\"dex\":\"MINSWAP_V2\""), post.body());
    assertTrue(post.body().contains("\"intent\":{"), post.body());
    assertTrue(
        post.body().contains("\"pool_id\":\"" + HEX.formatHex(MINSWAP_V2_POOL_ID) + "\""),
        post.body());
    assertTrue(
        post.body()
            .contains(
                "\"offer\":{\"asset\":\""
                    + HEX.formatHex(MINSWAP_V2_OFFER_POLICY)
                    + "."
                    + HEX.formatHex(MINSWAP_V2_OFFER_NAME)
                    + "\",\"amount\":\""
                    + MINSWAP_V2_OFFER_AMOUNT
                    + "\"}"),
        post.body());
    assertTrue(
        post.body()
            .contains(
                "\"minimum_receive\":{\"asset\":\"lovelace\",\"amount\":\""
                    + MINSWAP_V2_MINIMUM_RECEIVE
                    + "\"}"),
        post.body());
  }

  @Test
  void nonCurrentCachedMinswapV2PoolPairLeavesOrderVisibleWithoutIntent()
      throws InterruptedException {
    poolPairsBody = minswapV2PoolPairsSnapshot(minswapV2PoolPairJson(), minswapV2PoolPairJson());
    coordinatorBody = minswapV2OrderTransaction();
    String txId =
        HEX.formatHex(ConwayTx.txId(ConwayTx.decodeTransaction(coordinatorBody).rawBody()));
    String url = "http://127.0.0.1:" + server.getAddress().getPort();
    CachedMinswapV2PoolPairResolver resolver =
        new CachedMinswapV2PoolPairResolver(
            url + "/dex/minswap-v2/pool-pairs", Duration.ofMinutes(1), Duration.ofMinutes(5));
    assertTrue(resolver.refreshNow(), "duplicate pool-pairs snapshot parses as ambiguous");

    try (PendingDexOrderPushSink sink =
        new PendingDexOrderPushSink(url, url, "stream-token", resolver)) {
      sink.accept(txBodyEvent("mainnet", txId, "raw/mainnet/tx/" + txId));

      assertTrue(coordinatorHit.await(5, TimeUnit.SECONDS), "coordinator fetch happened");
      assertTrue(hubHit.await(5, TimeUnit.SECONDS), "pending-order push happened");
    }

    Recorded post =
        requests.stream()
            .filter(r -> r.path().equals("/v1/stream/pending-order"))
            .findFirst()
            .orElseThrow();
    assertTrue(post.body().contains("\"dex\":\"MINSWAP_V2\""), post.body());
    assertFalse(post.body().contains("\"intent\""), post.body());
  }

  @Test
  void blankRawObjectKeyTriggersNoFetch() throws InterruptedException {
    try (PendingDexOrderPushSink sink = sink()) {
      sink.accept(txBodyEvent(""));

      assertFalse(coordinatorHit.await(250, TimeUnit.MILLISECONDS), "blank key is ignored");
      assertEquals(0, requests.size(), "no HTTP request for a blank raw object key");
    }
  }

  @Test
  void malformedRawObjectKeyTriggersNoFetch() throws InterruptedException {
    try (PendingDexOrderPushSink sink = sink()) {
      sink.accept(txBodyEvent("raw/preview/tx/abcd"));

      assertFalse(coordinatorHit.await(250, TimeUnit.MILLISECONDS), "malformed key is ignored");
      assertEquals(0, requests.size(), "no HTTP request for a malformed raw object key");
    }
  }

  private void assertNoHubPost() throws InterruptedException {
    assertHubPostCount(0);
  }

  private void assertHubPostCount(long expected) throws InterruptedException {
    Thread.sleep(250);
    assertEquals(
        expected,
        requests.stream().filter(r -> r.path().equals("/v1/stream/pending-order")).count(),
        requests.toString());
  }

  private static byte[] minswapV1OrderTransaction() {
    return minswapV1OrderTransaction(minswapV1OrderOutput());
  }

  private static byte[] minswapV1OrderTransactionWithDatumHash() {
    return minswapV1OrderTransaction(minswapV1OrderOutputWithDatumHash());
  }

  private static byte[] minswapV1OrderTransactionWithoutDatum() {
    return minswapV1OrderTransaction(minswapV1OrderOutputWithoutDatum());
  }

  private static byte[] minswapV1OrderTransaction(byte[] output) {
    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x11))
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(output)
            .writeUInt(2)
            .writeUInt(170_000L)
            .writeUInt(15)
            .writeUInt(1)
            .toByteArray();
    return standaloneTransaction(rawBody);
  }

  private static byte[] minswapV2OrderTransaction() {
    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x44))
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(minswapV2OrderOutput())
            .writeUInt(2)
            .writeUInt(170_000L)
            .writeUInt(15)
            .writeUInt(1)
            .toByteArray();
    return standaloneTransaction(rawBody);
  }

  private static byte[] sundaeOrderTransaction(SundaeOrderFixture order) {
    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x22))
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(sundaeOrderOutput(order))
            .writeUInt(2)
            .writeUInt(170_000L)
            .writeUInt(15)
            .writeUInt(1)
            .toByteArray();
    return standaloneTransaction(rawBody);
  }

  private static byte[] spendingTransaction(String consumedTxId, long consumedOutputIndex) {
    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(HEX.parseHex(consumedTxId))
            .writeUInt(consumedOutputIndex)
            .writeUInt(2)
            .writeUInt(170_000L)
            .writeUInt(15)
            .writeUInt(1)
            .toByteArray();
    return standaloneTransaction(rawBody);
  }

  private static byte[] standaloneTransaction(byte[] rawBody) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(rawBody)
        .writeMapHeader(0)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] dijkstraStandaloneTransaction(byte[] rawBody) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawBody)
        .writeMapHeader(0)
        .writeNull()
        .toByteArray();
  }

  private static byte[] minswapV1OrderOutput() {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeBytes(TestBech32.decode(MINSWAP_V1_ORDER_ADDRESS))
        .writeUInt(1)
        .writeUInt(9_000_000L)
        .writeUInt(2)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeCborInCbor(orderDatum(0, asset(), 1_234L, BATCHER_FEE, DEPOSIT_ADA))
        .toByteArray();
  }

  private static byte[] minswapV1OrderOutputWithDatumHash() {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeBytes(TestBech32.decode(MINSWAP_V1_ORDER_ADDRESS))
        .writeUInt(1)
        .writeUInt(9_000_000L)
        .writeUInt(2)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(filled(32, 0x5a))
        .toByteArray();
  }

  private static byte[] minswapV1OrderOutputWithoutDatum() {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(TestBech32.decode(MINSWAP_V1_ORDER_ADDRESS))
        .writeUInt(1)
        .writeUInt(9_000_000L)
        .toByteArray();
  }

  private static byte[] minswapV2OrderOutput() {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeBytes(TestBech32.decode(MINSWAP_V2_ORDER_ADDRESS))
        .writeUInt(1)
        .writeArrayHeader(2)
        .writeUInt(2_700_000L)
        .writeMapHeader(1)
        .writeBytes(MINSWAP_V2_OFFER_POLICY)
        .writeMapHeader(1)
        .writeBytes(MINSWAP_V2_OFFER_NAME)
        .writeUInt(MINSWAP_V2_OFFER_AMOUNT)
        .writeUInt(2)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeCborInCbor(MINSWAP_V2_INLINE_DATUM)
        .toByteArray();
  }

  private static byte[] sundaeOrderOutput(SundaeOrderFixture order) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeBytes(TestBech32.decode(order.address()))
        .writeUInt(1)
        .writeUInt(order.coin())
        .writeUInt(2)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeCborInCbor(order.inlineDatum())
        .toByteArray();
  }

  private static void assertSundaeOrderPost(Recorded post, String status, String txId) {
    assertEquals("POST", post.method());
    assertEquals("network=mainnet", post.rawQuery());
    assertEquals("Bearer stream-token", post.auth());
    assertTrue(post.body().contains("\"status\":\"" + status + "\""), post.body());
    assertTrue(post.body().contains("\"dex\":\"SUNDAESWAP_V3\""), post.body());
    assertTrue(post.body().contains("\"tx_id\":\"" + txId + "\""), post.body());
    assertTrue(post.body().contains("\"output_index\":0"), post.body());
    assertTrue(post.body().contains("\"pool_id\":\"" + SUNDAE_NIGHT_USDM.poolId() + "\""));
    assertTrue(
        post.body()
            .contains(
                "\"offer\":{\"asset\":\""
                    + SUNDAE_NIGHT_USDM.offerAsset()
                    + "\",\"amount\":\""
                    + SUNDAE_NIGHT_USDM.offerAmount()
                    + "\"}"),
        post.body());
    assertTrue(
        post.body()
            .contains(
                "\"minimum_receive\":{\"asset\":\""
                    + SUNDAE_NIGHT_USDM.minimumReceiveAsset()
                    + "\",\"amount\":\""
                    + SUNDAE_NIGHT_USDM.minimumReceiveAmount()
                    + "\"}"),
        post.body());
  }

  private static String minswapV2PoolPairsSnapshot(String... pairs) {
    String[] actual = pairs.length == 0 ? new String[] {minswapV2PoolPairJson()} : pairs;
    return "{\"tip\":{\"slot\":123,\"hash\":\""
        + "aa".repeat(32)
        + "\"},\"pair_count\":"
        + actual.length
        + ",\"pairs\":["
        + String.join(",", actual)
        + "]}";
  }

  private static String minswapV2PoolPairJson() {
    String lpAsset =
        HEX.formatHex(MINSWAP_V2_AUTHEN_POLICY) + "." + HEX.formatHex(MINSWAP_V2_POOL_ID);
    String offerAsset =
        HEX.formatHex(MINSWAP_V2_OFFER_POLICY) + "." + HEX.formatHex(MINSWAP_V2_OFFER_NAME);
    return "{\"lp_asset\":\""
        + lpAsset
        + "\",\"pool_id\":\""
        + HEX.formatHex(MINSWAP_V2_POOL_ID)
        + "\",\"asset_a\":{\"ada\":true},\"asset_b\":{\"policy_id\":\""
        + HEX.formatHex(MINSWAP_V2_OFFER_POLICY)
        + "\",\"asset_name\":\""
        + HEX.formatHex(MINSWAP_V2_OFFER_NAME)
        + "\",\"asset_id\":\""
        + offerAsset
        + "\"}}";
  }

  private static byte[] orderDatum(
      long stepAlt,
      byte[] desiredAsset,
      long receiveAmount,
      BigInteger batcherFee,
      BigInteger depositAda) {
    CborWriter w = new CborWriter();
    w.writeTag(121).writeArrayHeader(6);
    w.writeTag(121).writeArrayHeader(0);
    w.writeTag(121).writeArrayHeader(0);
    w.writeTag(122).writeArrayHeader(0);
    writeConstr(w, stepAlt, 2);
    w.writeEncoded(desiredAsset);
    w.writeUInt(receiveAmount);
    w.writeUInt(batcherFee.longValueExact());
    w.writeUInt(depositAda.longValueExact());
    return w.toByteArray();
  }

  private static byte[] asset() {
    return new CborWriter()
        .writeTag(121)
        .writeArrayHeader(2)
        .writeBytes(TOKEN_POLICY)
        .writeBytes(TOKEN_NAME)
        .toByteArray();
  }

  private static void writeConstr(CborWriter w, long alternative, long fields) {
    if (alternative >= 0 && alternative <= 6) {
      w.writeTag(121 + alternative).writeArrayHeader(fields);
    } else {
      w.writeTag(102).writeArrayHeader(2).writeUInt(alternative).writeArrayHeader(fields);
    }
  }

  private static byte[] filled(int len, int fill) {
    byte[] b = new byte[len];
    Arrays.fill(b, (byte) fill);
    return b;
  }

  private static SundaeOrderFixture loadSundaeOrderFixture(String resource) {
    Properties p = new Properties();
    try (InputStream in = PendingDexOrderPushSinkTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing resource " + resource);
      }
      p.load(in);
    } catch (IOException e) {
      throw new IllegalStateException("failed to read " + resource, e);
    }
    return new SundaeOrderFixture(
        required(p, "address"),
        longValue(p, "coin"),
        required(p, "pool_id"),
        hex(p, "inline_datum"),
        assetId(p, "offer"),
        required(p, "offer_amount"),
        assetId(p, "minimum_receive"),
        required(p, "minimum_receive_amount"));
  }

  private static String assetId(Properties p, String prefix) {
    return required(p, prefix + "_policy") + "." + required(p, prefix + "_name");
  }

  private static byte[] hex(Properties p, String key) {
    return HEX.parseHex(required(p, key));
  }

  private static long longValue(Properties p, String key) {
    return Long.parseLong(required(p, key));
  }

  private static String required(Properties p, String key) {
    String value = p.getProperty(key);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException("missing " + key);
    }
    return value.trim();
  }

  private record SundaeOrderFixture(
      String address,
      long coin,
      String poolId,
      byte[] inlineDatum,
      String offerAsset,
      String offerAmount,
      String minimumReceiveAsset,
      String minimumReceiveAmount) {}
}
