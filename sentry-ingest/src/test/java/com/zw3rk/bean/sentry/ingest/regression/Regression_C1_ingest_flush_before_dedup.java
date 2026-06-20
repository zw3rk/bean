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
package com.zw3rk.bean.sentry.ingest.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.sentry.event.IngestBatch;
import com.zw3rk.bean.sentry.event.IngestBatchCodec;
import com.zw3rk.bean.sentry.event.SentryEvent;
import com.zw3rk.bean.sentry.event.SentryEventCodec;
import com.zw3rk.bean.sentry.event.SentryPayload;
import com.zw3rk.bean.sentry.ingest.IngestConfig;
import com.zw3rk.bean.sentry.ingest.IngestServer;
import com.zw3rk.bean.sentry.ingest.LocalFsObjectStore;
import com.zw3rk.bean.sentry.ingest.MetadataSink;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Review finding C1 (lode/research/bean-sentry/code-review.md): the ingest recorded the dedup key
 * <em>before</em> {@code flush()} made the event durable. So if a flush fails (and the edge
 * retries), the event is deduped on retry and <b>never written</b> — silent loss, contradicting the
 * at-least- once contract.
 *
 * <p>This drives a batch whose <b>first</b> flush fails; the edge retries; the event must end up
 * durable. With the bug the retry dedups it away (durable stays empty).
 */
final class Regression_C1_ingest_flush_before_dedup {

  /**
   * A sink whose first flush fails; unflushed accepts are lost (not durable), as a real one would.
   */
  private static final class FlakyMetadataSink implements MetadataSink {
    final List<SentryEvent> durable = new ArrayList<>();
    private final List<SentryEvent> pending = new ArrayList<>();
    private int flushes = 0;

    @Override
    public synchronized void accept(SentryEvent event) {
      pending.add(event);
    }

    @Override
    public synchronized void flush() {
      if (++flushes == 1) {
        pending.clear(); // a failed flush does NOT make the in-flight accepts durable
        throw new IllegalStateException("simulated disk failure");
      }
      durable.addAll(pending);
      pending.clear();
    }

    @Override
    public void close() {}
  }

  private static byte[] eventRecord() {
    byte[] id = new byte[32];
    Arrays.fill(id, (byte) 0x11);
    return SentryEventCodec.encode(
        new SentryEvent(
            SentryEvent.SCHEMA_VERSION,
            "ev-C1",
            "fra-01",
            "boot",
            1,
            1,
            1,
            0,
            "c",
            "hmac",
            "k",
            "preview",
            2L,
            "light-body",
            "bean-sentry/0.1",
            new SentryPayload.TxIdSeen(id, 10, "n2n", true)));
  }

  private static HttpResponse<String> post(int port, byte[] body)
      throws IOException, InterruptedException {
    return HttpClient.newHttpClient()
        .send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/ingest/batch"))
                .header("Content-Type", "application/cbor")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build(),
            HttpResponse.BodyHandlers.ofString());
  }

  @Test
  @Timeout(30)
  void retryAfterAFlushFailureStillPersistsTheEvent(@TempDir Path dir)
      throws IOException, InterruptedException {
    IngestConfig config = new IngestConfig("127.0.0.1", 0, dir, 64L << 20, "", 1000);
    FlakyMetadataSink sink = new FlakyMetadataSink();
    try (IngestServer server =
        new IngestServer(config, new LocalFsObjectStore(config.objectRoot()), sink)) {
      server.start();
      byte[] batch =
          IngestBatchCodec.encode(
              new IngestBatch(
                  IngestBatch.SCHEMA_VERSION, "fra-01", "boot", List.of(eventRecord()), List.of()));

      // First delivery: the flush fails → 503, nothing durable yet, dedup must NOT have marked it.
      assertEquals(503, post(server.port(), batch).statusCode(), "flush failure should 503");
      assertEquals(0, sink.durable.size(), "nothing durable after the failed flush");

      // The edge retries the same batch: now the event MUST be persisted (not deduped away).
      assertEquals(200, post(server.port(), batch).statusCode());
      assertEquals(1, sink.durable.size(), "the event must be durable after the retry");
      assertTrue(sink.durable.get(0).eventId().equals("ev-C1"));
    }
  }
}
