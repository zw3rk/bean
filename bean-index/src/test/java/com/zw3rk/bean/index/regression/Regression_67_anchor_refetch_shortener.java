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
package com.zw3rk.bean.index.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.index.anchor.AnchorResolver;
import com.zw3rk.bean.index.anchor.AnchorRetryJob;
import com.zw3rk.bean.index.anchor.BlobStore;
import com.zw3rk.bean.index.anchor.MetadataAnchorSink;
import com.zw3rk.bean.index.anchor.MetadataArchive;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Regression for RCA #67 / ADR-0036: a pool whose on-chain anchor is a URL-shortener was recorded
 * {@code hash_verified='UNFETCHABLE'} once and stayed that way forever — {@code AnchorArchiveJob}'s
 * in-memory seen-cache never re-fetches a seen anchor, and a plain restart is backend-conditional.
 * The bounded {@link AnchorRetryJob} re-resolves the CH-recorded failed set through the <b>real</b>
 * {@link AnchorResolver} (which now follows the 3xx), emitting a fresh {@code OK} row with the same
 * sort key and a newer {@code updated_at} so ReplacingMergeTree supersedes the stale UNFETCHABLE row
 * — non-destructively (no DELETE) and preserving the true {@code first_seen_onchain}.
 */
final class Regression_67_anchor_refetch_shortener {

  private HttpServer server;
  private String base;
  private static final byte[] DOCUMENT =
      "{\"ticker\":\"BEAN\"} behind a shortener".getBytes(StandardCharsets.UTF_8);

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    base = "http://127.0.0.1:" + server.getAddress().getPort();
    server.createContext("/", this::route);
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private void route(HttpExchange x) throws IOException {
    switch (x.getRequestURI().getPath()) {
      case "/short" -> { // the shortener: 302 → /final (what the #71 fix now follows)
        x.getResponseHeaders().set("Location", "/final");
        x.sendResponseHeaders(302, -1);
        x.close();
      }
      case "/final" -> {
        x.sendResponseHeaders(200, DOCUMENT.length);
        x.getResponseBody().write(DOCUMENT);
        x.close();
      }
      default -> {
        x.sendResponseHeaders(404, -1);
        x.close();
      }
    }
  }

  private static final class RecordingSink implements MetadataAnchorSink {
    final List<MetadataArchive.ArchiveRow> rows = new CopyOnWriteArrayList<>();

    @Override
    public void accept(MetadataArchive.ArchiveRow row) {
      rows.add(row);
    }

    @Override
    public void flush() {}
  }

  @Test
  void staleUnfetchableShortenerRowIsResolvedToOkOnRetry() {
    byte[] onchainHash = Blake2b.hash256(DOCUMENT);

    // The real resolver, redirect-following with a loopback-allowing policy (the stub is on 127.0.0.1).
    AnchorResolver resolver =
        new AnchorResolver(
            HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(),
            addr -> true,
            1 << 20,
            Duration.ofSeconds(5));
    Map<String, byte[]> stored = new HashMap<>();
    BlobStore store = stored::put;
    MetadataArchive archive = new MetadataArchive(resolver, store);
    RecordingSink sink = new RecordingSink();

    // The CH-recorded failed set: one pool, currently UNFETCHABLE, first seen long ago at t=100.
    AnchorRetryJob.FailedAnchorSource source =
        () ->
            List.of(
                new AnchorRetryJob.FailedAnchor(
                    "mainnet",
                    "pool",
                    "pool1shortener",
                    base + "/short",
                    HexFormat.of().formatHex(onchainHash),
                    100L));

    AnchorRetryJob job = new AnchorRetryJob(source, archive, sink, 1, 0L);
    AnchorRetryJob.Summary summary = job.runOnce(9000L);

    assertEquals(1, summary.retried());
    assertEquals(1, summary.ok(), "the shortener is followed to its 200 and verified");

    assertEquals(1, sink.rows.size());
    MetadataArchive.ArchiveRow row = sink.rows.get(0);
    assertEquals("OK", row.hashVerified(), "the fresh OK supersedes the stale UNFETCHABLE (RMT)");
    assertEquals("NONE", row.reason());
    assertEquals(200, row.httpStatus());
    assertEquals(100L, row.firstSeenOnchain(), "first_seen_onchain is NOT regressed to the retry time");
    assertEquals(9000L, row.updatedAt(), "updated_at advances so the OK wins on merge");

    // The verified bytes are content-addressed by the on-chain hash — the document survives.
    byte[] blob = stored.get("raw/mainnet/meta/" + HexFormat.of().formatHex(onchainHash));
    assertNotNull(blob, "the verified document is archived");
    assertArrayEquals(DOCUMENT, blob);
  }
}
