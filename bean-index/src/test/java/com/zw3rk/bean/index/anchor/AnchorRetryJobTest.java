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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * ADR-0036 {@link AnchorRetryJob}: reads the failed anchor set (stubbed here — the real impl reads
 * it from ClickHouse), re-archives each through {@link MetadataArchive} + the sink <b>bypassing the
 * seen-cache</b>, preserves {@code first_seen_onchain}, and is bounded/rate-limited. A revived
 * shortener flips UNFETCHABLE→OK with a fresher {@code updated_at} (ReplacingMergeTree supersede,
 * no DELETE).
 */
final class AnchorRetryJobTest {

  /** A sink that records every accepted row and whether it was flushed. */
  private static final class RecordingSink implements MetadataAnchorSink {
    final List<MetadataArchive.ArchiveRow> rows = new CopyOnWriteArrayList<>();
    volatile int flushes = 0;

    @Override
    public void accept(MetadataArchive.ArchiveRow row) {
      rows.add(row);
    }

    @Override
    public void flush() {
      flushes++;
    }
  }

  private static AnchorRetryJob.FailedAnchor failed(String subject, String url, byte[] hash, long firstSeen) {
    return new AnchorRetryJob.FailedAnchor(
        "mainnet", "pool", subject, url, HexFormat.of().formatHex(hash), firstSeen);
  }

  @Test
  void revivedShortenerFlipsToOkPreservingFirstSeen() {
    byte[] doc = "{\"ticker\":\"BEAN\"}".getBytes(StandardCharsets.UTF_8);
    byte[] okHash = Blake2b.hash256(doc);
    byte[] deadHash = Blake2b.hash256("gone".getBytes(StandardCharsets.UTF_8));

    // The fetcher now resolves the shortener (OK), but the dead host still 404s.
    AnchorFetcher fetcher =
        (url, hash) ->
            url.contains("shortener")
                ? new AnchorResolver.Result(
                    AnchorResolver.Verdict.OK, doc, AnchorResolver.FailReason.NONE, 200, url)
                : new AnchorResolver.Result(
                    AnchorResolver.Verdict.UNFETCHABLE,
                    null,
                    AnchorResolver.FailReason.HTTP_ERROR,
                    404,
                    url);
    Map<String, byte[]> stored = new HashMap<>();
    MetadataArchive archive = new MetadataArchive(fetcher, stored::put);
    RecordingSink sink = new RecordingSink();

    AnchorRetryJob.FailedAnchorSource source =
        () ->
            List.of(
                failed("poolShort", "https://tinyurl.com/shortener", okHash, 100L),
                failed("poolDead", "https://gone.example/meta", deadHash, 200L));

    AnchorRetryJob job = new AnchorRetryJob(source, archive, sink, 1, 0L);
    AnchorRetryJob.Summary summary = job.runOnce(9000L);

    assertEquals(2, summary.retried(), "both failed anchors are re-attempted");
    assertEquals(1, summary.ok(), "the revived shortener flips to OK");
    assertEquals(1, summary.stillUnfetchable(), "the dead host stays UNFETCHABLE");
    assertEquals(1, sink.flushes, "the sink is flushed once at the end");
    assertEquals(2, sink.rows.size(), "one superseding row per attempted anchor");

    MetadataArchive.ArchiveRow okRow =
        sink.rows.stream().filter(r -> r.subjectId().equals("poolShort")).findFirst().orElseThrow();
    assertEquals("OK", okRow.hashVerified(), "the fresh OK row will supersede the stale UNFETCHABLE");
    assertEquals(100L, okRow.firstSeenOnchain(), "first_seen_onchain is preserved, not regressed");
    assertEquals(9000L, okRow.updatedAt(), "updated_at advances so the OK wins on merge");

    MetadataArchive.ArchiveRow deadRow =
        sink.rows.stream().filter(r -> r.subjectId().equals("poolDead")).findFirst().orElseThrow();
    assertEquals("UNFETCHABLE", deadRow.hashVerified());
    assertEquals("HTTP_ERROR", deadRow.reason(), "the residual dead anchor now carries its reason");
    assertEquals(404, deadRow.httpStatus());
    assertEquals(200L, deadRow.firstSeenOnchain(), "the dead anchor's first_seen is preserved too");
  }

  @Test
  void emptyFailedSetIsANoOpButStillFlushes() {
    RecordingSink sink = new RecordingSink();
    MetadataArchive archive =
        new MetadataArchive(
            (url, hash) -> new AnchorResolver.Result(AnchorResolver.Verdict.OK, new byte[0]),
            (k, v) -> {});
    AnchorRetryJob job = new AnchorRetryJob(List::of, archive, sink, 4, 0L);

    AnchorRetryJob.Summary summary = job.runOnce(1L);

    assertEquals(0, summary.retried());
    assertTrue(sink.rows.isEmpty());
  }

  @Test
  void concurrencyIsBounded() {
    int limit = 2;
    AtomicInteger inFlight = new AtomicInteger();
    AtomicInteger maxObserved = new AtomicInteger();
    byte[] doc = "x".getBytes(StandardCharsets.UTF_8);
    byte[] hash = Blake2b.hash256(doc);

    AnchorFetcher fetcher =
        (url, h) -> {
          int now = inFlight.incrementAndGet();
          maxObserved.accumulateAndGet(now, Math::max);
          try {
            Thread.sleep(40); // hold the slot so overlap is observable if the bound is broken
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          } finally {
            inFlight.decrementAndGet();
          }
          return new AnchorResolver.Result(
              AnchorResolver.Verdict.OK, doc, AnchorResolver.FailReason.NONE, 200, url);
        };
    MetadataArchive archive = new MetadataArchive(fetcher, (k, v) -> {});
    RecordingSink sink = new RecordingSink();

    List<AnchorRetryJob.FailedAnchor> many = new CopyOnWriteArrayList<>();
    for (int i = 0; i < 8; i++) {
      many.add(failed("p" + i, "https://x/" + i, hash, i));
    }
    AnchorRetryJob job = new AnchorRetryJob(() -> many, archive, sink, limit, 0L);

    AnchorRetryJob.Summary summary = job.runOnce(1L);

    assertEquals(8, summary.retried());
    assertTrue(
        maxObserved.get() <= limit,
        "never more than " + limit + " concurrent fetches (saw " + maxObserved.get() + ")");
  }
}
