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

import com.sun.net.httpserver.HttpServer;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.index.cnt.Bech32;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.sentry.event.SentryEvent;
import com.zw3rk.bean.sentry.event.SentryPayload;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Deterministic local evidence for the pending/filled DEX-order latency path. */
public final class PendingOrderEvidenceMain {

  private static final HexFormat HEX = HexFormat.of();
  private static final String NETWORK = "mainnet";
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

  private PendingOrderEvidenceMain() {}

  public static void main(String[] args) throws Exception {
    Path out = parseOut(args);
    Files.createDirectories(out);

    byte[] pendingTx = minswapV1OrderTransaction();
    String pendingTxId = txId(pendingTx);
    byte[] spendingTx = spendingTransaction(pendingTxId, 0);
    String spendingTxId = txId(spendingTx);
    String pendingKey = "raw/" + NETWORK + "/tx/" + pendingTxId;
    String spendingKey = "raw/" + NETWORK + "/tx/" + spendingTxId;
    Instant pendingObservedAt = Instant.now();
    Instant spendingObservedAt;

    EvidenceServer evidence =
        new EvidenceServer(
            Map.of(
                PendingDexOrderPushSink.keySuffix(pendingKey).orElseThrow(), pendingTx,
                PendingDexOrderPushSink.keySuffix(spendingKey).orElseThrow(), spendingTx));
    evidence.start();
    String streamFrames;
    StreamCapture stream = evidence.openStreamSubscriber();
    try {
      try (PendingDexOrderPushSink sink =
          new PendingDexOrderPushSink(evidence.url(), evidence.url(), "local-evidence-token")) {
        evidence.awaitStreamSubscriber();

        sink.accept(txBodyEvent("pending-body", pendingTxId, pendingKey, pendingObservedAt));
        evidence.awaitCoordinatorFetches(1);
        evidence.awaitPosts(1);

        spendingObservedAt = Instant.now();
        sink.accept(txBodyEvent("spending-body", spendingTxId, spendingKey, spendingObservedAt));
        evidence.awaitCoordinatorFetches(2);
        evidence.awaitPosts(2);
        stream.awaitPendingOrderFrames(2);
        streamFrames = stream.frames();
      }
    } finally {
      evidence.stop();
      stream.close();
    }

    boolean pendingSeen =
        evidence.posts().stream().anyMatch(p -> p.contains("\"status\":\"pending\""));
    boolean filledSeen =
        evidence.posts().stream().anyMatch(p -> p.contains("\"status\":\"filled\""));
    long decodedIntents = evidence.posts().stream().filter(p -> p.contains("\"intent\":")).count();
    if (!pendingSeen || !filledSeen || decodedIntents != 2) {
      throw new IllegalStateException(
          "expected both pending and filled posts, got " + evidence.posts());
    }

    byte[] minswapV2Tx = minswapV2OrderTransaction();
    String minswapV2TxId = txId(minswapV2Tx);
    String minswapV2Key = "raw/" + NETWORK + "/tx/" + minswapV2TxId;
    Instant minswapV2ObservedAt = Instant.now();
    String minswapV2PoolPairs = minswapV2PoolPairsSnapshot();
    EvidenceServer minswapV2Evidence =
        new EvidenceServer(
            Map.of(PendingDexOrderPushSink.keySuffix(minswapV2Key).orElseThrow(), minswapV2Tx),
            minswapV2PoolPairs);
    minswapV2Evidence.start();
    try {
      CachedMinswapV2PoolPairResolver resolver =
          new CachedMinswapV2PoolPairResolver(
              minswapV2Evidence.url() + "/dex/minswap-v2/pool-pairs",
              Duration.ofMinutes(1),
              Duration.ofMinutes(5));
      if (!resolver.refreshNow()) {
        throw new IllegalStateException("expected local Minswap V2 pool-pair snapshot refresh");
      }
      try (PendingDexOrderPushSink sink =
          new PendingDexOrderPushSink(
              minswapV2Evidence.url(), minswapV2Evidence.url(), "local-evidence-token", resolver)) {
        sink.accept(
            txBodyEvent(
                "minswap-v2-pending-body", minswapV2TxId, minswapV2Key, minswapV2ObservedAt));
        minswapV2Evidence.awaitCoordinatorFetches(1);
        minswapV2Evidence.awaitPosts(1);
      }
    } finally {
      minswapV2Evidence.stop();
    }

    String minswapV2Post =
        minswapV2Evidence.posts().stream()
            .filter(p -> p.contains("\"dex\":\"MINSWAP_V2\""))
            .findFirst()
            .orElseThrow(() -> new IllegalStateException("expected Minswap V2 pending post"));
    if (!minswapV2Post.contains("\"intent\":{")
        || !minswapV2Post.contains("\"pool_id\":\"" + HEX.formatHex(MINSWAP_V2_POOL_ID) + "\"")
        || !minswapV2Post.contains(
            "\"minimum_receive\":{\"asset\":\"lovelace\",\"amount\":\""
                + MINSWAP_V2_MINIMUM_RECEIVE
                + "\"}")) {
      throw new IllegalStateException(
          "expected decoded Minswap V2 pending intent, got " + minswapV2Post);
    }

    writeTxBodySeen(
        out.resolve("tx-body-seen.jsonl"),
        pendingTxId,
        pendingKey,
        pendingObservedAt.toString(),
        spendingTxId,
        spendingKey,
        spendingObservedAt.toString());
    writeBodyArtifact(out.resolve("bodies"), pendingTxId, pendingTx);
    writeBodyArtifact(out.resolve("bodies"), spendingTxId, spendingTx);
    writeBodyArtifact(out.resolve("bodies"), minswapV2TxId, minswapV2Tx);
    writeCoordinatorFetches(out.resolve("coordinator-fetches.tsv"), evidence.fetches());
    writeSingleTxBodySeen(
        out.resolve("minswap-v2-tx-body-seen.jsonl"),
        minswapV2TxId,
        minswapV2Key,
        minswapV2ObservedAt.toString());
    writeCoordinatorFetches(
        out.resolve("minswap-v2-coordinator-fetches.tsv"), minswapV2Evidence.fetches());
    writePosts(out.resolve("minswap-v2-pending-order-post.jsonl"), List.of(minswapV2Post));
    Files.writeString(
        out.resolve("minswap-v2-pool-pairs.json"),
        minswapV2PoolPairs + "\n",
        StandardCharsets.UTF_8);
    writePosts(out.resolve("pending-order-posts.jsonl"), evidence.posts());
    writeFrames(out.resolve("stream-frames.txt"), streamFrames);
    writeSummary(
        out.resolve("summary.properties"),
        pendingTxId,
        spendingTxId,
        evidence.fetches().size(),
        evidence.posts().size(),
        countPendingOrderFrames(streamFrames),
        decodedIntents,
        pendingSeen,
        filledSeen,
        minswapV2TxId);

    System.out.println("pending_order_evidence_dir=" + out.toAbsolutePath());
    System.out.println("pending_tx_id=" + pendingTxId);
    System.out.println("spending_tx_id=" + spendingTxId);
  }

  private static Path parseOut(String[] args) {
    for (int i = 0; i < args.length; i++) {
      if ("--out".equals(args[i]) && i + 1 < args.length) {
        return Path.of(args[i + 1]);
      }
      if (args[i].startsWith("--out=")) {
        return Path.of(args[i].substring("--out=".length()));
      }
    }
    throw new IllegalArgumentException("usage: PendingOrderEvidenceMain --out <dir>");
  }

  private static SentryEvent txBodyEvent(
      String eventId, String txIdHex, String rawObjectKey, Instant observedAt) {
    return new SentryEvent(
        SentryEvent.SCHEMA_VERSION,
        eventId,
        "local-sensor",
        "local-batch",
        1,
        unixNanos(observedAt),
        1,
        0,
        "local-peer",
        "local-peer-hash",
        "local-key",
        NETWORK,
        2L,
        "light-body",
        "local-validator",
        new SentryPayload.TxBodySeen(
            HEX.parseHex(txIdHex),
            new byte[32],
            3,
            SentryPayload.VerifyStatus.UNKNOWN,
            rawObjectKey,
            "local-evidence"));
  }

  private static long unixNanos(Instant instant) {
    return Math.addExact(
        Math.multiplyExact(instant.getEpochSecond(), 1_000_000_000L), instant.getNano());
  }

  private static byte[] minswapV1OrderTransaction() {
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
            .writeEncoded(minswapV1OrderOutput())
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

  private static byte[] minswapV1OrderOutput() {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeBytes(Bech32.decode(MINSWAP_V1_ORDER_ADDRESS).data())
        .writeUInt(1)
        .writeUInt(9_000_000L)
        .writeUInt(2)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeCborInCbor(orderDatum(0, asset(), 1_234L, BATCHER_FEE, DEPOSIT_ADA))
        .toByteArray();
  }

  private static byte[] minswapV2OrderOutput() {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeBytes(Bech32.decode(MINSWAP_V2_ORDER_ADDRESS).data())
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

  private static String minswapV2PoolPairsSnapshot() {
    return "{\"tip\":{\"slot\":123,\"hash\":\""
        + "aa".repeat(32)
        + "\"},\"pair_count\":1,\"pairs\":["
        + minswapV2PoolPairJson()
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

  private static void writeConstr(CborWriter w, long alternative, long fields) {
    if (alternative >= 0 && alternative <= 6) {
      w.writeTag(121 + alternative).writeArrayHeader(fields);
    } else {
      w.writeTag(102).writeArrayHeader(2).writeUInt(alternative).writeArrayHeader(fields);
    }
  }

  private static byte[] filled(int len, int value) {
    byte[] out = new byte[len];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) value;
    }
    return out;
  }

  private static String txId(byte[] tx) {
    return HEX.formatHex(ConwayTx.txId(ConwayTx.decodeTransaction(tx).rawBody()));
  }

  private static void writeTxBodySeen(
      Path file,
      String pendingTxId,
      String pendingKey,
      String pendingObservedAt,
      String spendingTxId,
      String spendingKey,
      String spendingObservedAt)
      throws IOException {
    Files.writeString(
        file,
        "{\"network\":\""
            + NETWORK
            + "\",\"tx_id\":\""
            + pendingTxId
            + "\",\"raw_object_key\":\""
            + pendingKey
            + "\",\"observed_at\":\""
            + pendingObservedAt
            + "\"}\n"
            + "{\"network\":\""
            + NETWORK
            + "\",\"tx_id\":\""
            + spendingTxId
            + "\",\"raw_object_key\":\""
            + spendingKey
            + "\",\"observed_at\":\""
            + spendingObservedAt
            + "\"}\n",
        StandardCharsets.UTF_8);
  }

  private static void writeSingleTxBodySeen(
      Path file, String txId, String rawObjectKey, String observedAt) throws IOException {
    Files.writeString(
        file,
        "{\"network\":\""
            + NETWORK
            + "\",\"tx_id\":\""
            + txId
            + "\",\"raw_object_key\":\""
            + rawObjectKey
            + "\",\"observed_at\":\""
            + observedAt
            + "\"}\n",
        StandardCharsets.UTF_8);
  }

  private static void writeCoordinatorFetches(Path file, List<Fetch> fetches) throws IOException {
    StringBuilder out =
        new StringBuilder("method\tpath\tstatus\tbody_bytes\tbody_sha256\tfetched_at\n");
    for (Fetch fetch : fetches) {
      out.append(fetch.method())
          .append('\t')
          .append(fetch.path())
          .append('\t')
          .append(fetch.status())
          .append('\t')
          .append(fetch.bodyBytes())
          .append('\t')
          .append(fetch.bodySha256())
          .append('\t')
          .append(fetch.fetchedAt())
          .append('\n');
    }
    Files.writeString(file, out.toString(), StandardCharsets.UTF_8);
  }

  private static void writeBodyArtifact(Path root, String txId, byte[] body) throws IOException {
    Path dir = root.resolve(NETWORK);
    Files.createDirectories(dir);
    Files.write(dir.resolve(txId + ".cbor"), body);
  }

  private static void writePosts(Path file, List<String> posts) throws IOException {
    Files.writeString(file, String.join("\n", posts) + "\n", StandardCharsets.UTF_8);
  }

  private static void writeFrames(Path file, String frames) throws IOException {
    Files.writeString(file, frames, StandardCharsets.UTF_8);
  }

  private static void writeSummary(
      Path file,
      String pendingTxId,
      String spendingTxId,
      int coordinatorFetches,
      int posts,
      int streamFrames,
      long decodedIntents,
      boolean pendingSeen,
      boolean filledSeen,
      String minswapV2TxId)
      throws IOException {
    Files.writeString(
        file,
        "network="
            + NETWORK
            + "\n"
            + "pending_tx_id="
            + pendingTxId
            + "\n"
            + "spending_tx_id="
            + spendingTxId
            + "\n"
            + "coordinator_fetches="
            + coordinatorFetches
            + "\n"
            + "pending_order_posts="
            + posts
            + "\n"
            + "stream_source=local_sse\n"
            + "stream_frames="
            + streamFrames
            + "\n"
            + "decoded_intents="
            + decodedIntents
            + "\n"
            + "pending_seen="
            + pendingSeen
            + "\n"
            + "filled_seen="
            + filledSeen
            + "\n"
            + "minswap_v2_pending_tx_id="
            + minswapV2TxId
            + "\n"
            + "minswap_v2_pending_seen=true\n"
            + "minswap_v2_decoded_intents=1"
            + "\n",
        StandardCharsets.UTF_8);
  }

  private static int countPendingOrderFrames(String frames) {
    int count = 0;
    int from = 0;
    while ((from = frames.indexOf("event: pending_order", from)) >= 0) {
      count++;
      from += "event: pending_order".length();
    }
    return count;
  }

  private static String sha256Hex(byte[] body) {
    try {
      return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(body));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 digest not available", e);
    }
  }

  private record Fetch(
      String method, String path, int status, int bodyBytes, String bodySha256, String fetchedAt) {}

  private static final class EvidenceServer {
    private final Map<String, byte[]> bodies;
    private final String minswapV2PoolPairs;
    private final List<Fetch> fetches = new CopyOnWriteArrayList<>();
    private final List<String> posts = new CopyOnWriteArrayList<>();
    private final List<Subscriber> subscribers = new CopyOnWriteArrayList<>();
    private final CountDownLatch streamConnected = new CountDownLatch(1);
    private ExecutorService executor;
    private HttpServer server;

    EvidenceServer(Map<String, byte[]> bodies) {
      this(bodies, null);
    }

    EvidenceServer(Map<String, byte[]> bodies, String minswapV2PoolPairs) {
      this.bodies = new LinkedHashMap<>(bodies);
      this.minswapV2PoolPairs = minswapV2PoolPairs;
    }

    void start() throws IOException {
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      executor = Executors.newCachedThreadPool();
      server.setExecutor(executor);
      server.createContext(
          "/",
          exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.startsWith("/v1/bodies/")) {
              String key = path.substring("/v1/bodies/".length());
              byte[] body = bodies.get(key);
              int status = body == null ? 404 : 200;
              fetches.add(
                  new Fetch(
                      exchange.getRequestMethod(),
                      path,
                      status,
                      body == null ? 0 : body.length,
                      body == null ? "" : sha256Hex(body),
                      Instant.now().toString()));
              exchange.sendResponseHeaders(status, body == null ? -1 : body.length);
              if (body != null) {
                exchange.getResponseBody().write(body);
              }
            } else if (path.equals("/v1/stream/pending-order")) {
              String post =
                  new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
              posts.add(post);
              broadcastPendingOrder(post);
              exchange.sendResponseHeaders(200, -1);
            } else if (path.equals("/v1/stream")
                && ("network=" + NETWORK).equals(exchange.getRequestURI().getRawQuery())) {
              exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
              exchange.getResponseHeaders().add("Cache-Control", "no-cache");
              exchange.sendResponseHeaders(200, 0);
              subscribers.add(new Subscriber(exchange.getResponseBody()));
              streamConnected.countDown();
              return;
            } else if (path.equals("/dex/minswap-v2/pool-pairs")
                && minswapV2PoolPairs != null) {
              byte[] response = minswapV2PoolPairs.getBytes(StandardCharsets.UTF_8);
              exchange.sendResponseHeaders(200, response.length);
              exchange.getResponseBody().write(response);
            } else {
              exchange.sendResponseHeaders(404, -1);
            }
            exchange.close();
          });
      server.start();
    }

    StreamCapture openStreamSubscriber() {
      StreamCapture stream = new StreamCapture(url() + "/v1/stream?network=" + NETWORK);
      stream.start();
      return stream;
    }

    String url() {
      return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    void awaitCoordinatorFetches(int expected) throws InterruptedException {
      awaitSize("coordinator fetch", fetches, expected);
    }

    void awaitPosts(int expected) throws InterruptedException {
      awaitSize("pending-order post", posts, expected);
    }

    void awaitStreamSubscriber() throws InterruptedException {
      if (!streamConnected.await(5, TimeUnit.SECONDS)) {
        throw new IllegalStateException("timed out waiting for local SSE subscriber");
      }
    }

    private void broadcastPendingOrder(String post) {
      byte[] frame =
          ("event: pending_order\n" + "data: " + post + "\n\n").getBytes(StandardCharsets.UTF_8);
      for (Subscriber subscriber : subscribers) {
        try {
          subscriber.write(frame);
        } catch (IOException e) {
          subscribers.remove(subscriber);
          subscriber.close();
        }
      }
    }

    private static void awaitSize(String label, List<?> values, int expected)
        throws InterruptedException {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (values.size() < expected && System.nanoTime() < deadline) {
        Thread.sleep(25);
      }
      if (values.size() < expected) {
        throw new IllegalStateException("timed out waiting for " + label + " " + expected);
      }
    }

    List<Fetch> fetches() {
      return fetches;
    }

    List<String> posts() {
      return posts;
    }

    void stop() {
      for (Subscriber subscriber : subscribers) {
        subscriber.close();
      }
      subscribers.clear();
      if (server != null) {
        server.stop(0);
      }
      if (executor != null) {
        executor.shutdownNow();
      }
    }
  }

  private record Subscriber(java.io.OutputStream out) {
    void write(byte[] frame) throws IOException {
      out.write(frame);
      out.flush();
    }

    void close() {
      try {
        out.close();
      } catch (IOException ignored) {
        // closing local evidence stream
      }
    }
  }

  private static final class StreamCapture implements AutoCloseable {
    private final String url;
    private final StringBuilder frames = new StringBuilder();
    private volatile HttpURLConnection connection;
    private volatile boolean closed;
    private volatile Throwable failure;
    private Thread thread;

    StreamCapture(String url) {
      this.url = url;
    }

    void start() {
      thread = new Thread(this::run, "pending-order-evidence-sse");
      thread.setDaemon(true);
      thread.start();
    }

    private void run() {
      try {
        connection = (HttpURLConnection) URI.create(url).toURL().openConnection();
        connection.setRequestMethod("GET");
        connection.setRequestProperty("Accept", "text/event-stream");
        connection.connect();
        if (connection.getResponseCode() != 200) {
          throw new IOException("SSE stream returned HTTP " + connection.getResponseCode());
        }
        try (InputStream in = connection.getInputStream()) {
          byte[] buf = new byte[512];
          int n;
          while ((n = in.read(buf)) >= 0) {
            synchronized (frames) {
              frames.append(new String(buf, 0, n, StandardCharsets.UTF_8));
            }
          }
        }
      } catch (Throwable t) {
        if (!closed) {
          failure = t;
        }
      }
    }

    void awaitPendingOrderFrames(int expected) throws InterruptedException {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (countPendingOrderFrames(frames()) < expected
          && failure == null
          && System.nanoTime() < deadline) {
        Thread.sleep(25);
      }
      if (failure != null) {
        throw new IllegalStateException("local SSE stream failed", failure);
      }
      if (countPendingOrderFrames(frames()) < expected) {
        throw new IllegalStateException("timed out waiting for local SSE pending_order frames");
      }
    }

    String frames() {
      synchronized (frames) {
        return frames.toString();
      }
    }

    @Override
    public void close() throws InterruptedException {
      closed = true;
      if (connection != null) {
        connection.disconnect();
      }
      if (thread != null) {
        thread.join(1000);
      }
    }
  }
}
