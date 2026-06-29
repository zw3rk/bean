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
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/** Deterministic local evidence for the pending/filled DEX-order latency path. */
public final class PendingOrderEvidenceMain {

  private static final HexFormat HEX = HexFormat.of();
  private static final String NETWORK = "mainnet";
  private static final String MINSWAP_V1_ORDER_ADDRESS =
      "addr1zxn9efv2f6w82hagxqtn62ju4m293tqvw0uhmdl64ch8uw6j2c79gy9l76sdg0xwhd7r0c0kna0tycz4y5s6mlenh8pq6s3z70";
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
                PendingDexOrderPushSink.keySuffix(pendingKey), pendingTx,
                PendingDexOrderPushSink.keySuffix(spendingKey), spendingTx));
    evidence.start();
    try (PendingDexOrderPushSink sink =
        new PendingDexOrderPushSink(evidence.url(), evidence.url(), "local-evidence-token")) {
      sink.accept(txBodyEvent("pending-body", pendingTxId, pendingKey, pendingObservedAt));
      evidence.awaitCoordinatorFetches(1);
      evidence.awaitPosts(1);

      spendingObservedAt = Instant.now();
      sink.accept(txBodyEvent("spending-body", spendingTxId, spendingKey, spendingObservedAt));
      evidence.awaitCoordinatorFetches(2);
      evidence.awaitPosts(2);
    } finally {
      evidence.stop();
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
    writeCoordinatorFetches(out.resolve("coordinator-fetches.tsv"), evidence.fetches());
    writePosts(out.resolve("pending-order-posts.jsonl"), evidence.posts());
    writeFrames(out.resolve("stream-frames.txt"), evidence.posts());
    writeSummary(
        out.resolve("summary.properties"),
        pendingTxId,
        spendingTxId,
        evidence.fetches().size(),
        evidence.posts().size(),
        decodedIntents,
        pendingSeen,
        filledSeen);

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

  private static void writeFrames(Path file, List<String> posts) throws IOException {
    StringBuilder out = new StringBuilder();
    for (String post : posts) {
      out.append("event: pending_order\n");
      out.append("data: ").append(post).append("\n\n");
    }
    Files.writeString(file, out.toString(), StandardCharsets.UTF_8);
  }

  private static void writeSummary(
      Path file,
      String pendingTxId,
      String spendingTxId,
      int coordinatorFetches,
      int posts,
      long decodedIntents,
      boolean pendingSeen,
      boolean filledSeen)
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
            + "decoded_intents="
            + decodedIntents
            + "\n"
            + "pending_seen="
            + pendingSeen
            + "\n"
            + "filled_seen="
            + filledSeen
            + "\n",
        StandardCharsets.UTF_8);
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
    private final List<Fetch> fetches = new CopyOnWriteArrayList<>();
    private final List<String> posts = new CopyOnWriteArrayList<>();
    private HttpServer server;

    EvidenceServer(Map<String, byte[]> bodies) {
      this.bodies = new LinkedHashMap<>(bodies);
    }

    void start() throws IOException {
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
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
              posts.add(
                  new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
              exchange.sendResponseHeaders(200, -1);
            } else {
              exchange.sendResponseHeaders(404, -1);
            }
            exchange.close();
          });
      server.start();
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
      if (server != null) {
        server.stop(0);
      }
    }
  }
}
