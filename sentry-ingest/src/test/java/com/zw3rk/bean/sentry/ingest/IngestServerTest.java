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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.sentry.event.IngestBatch;
import com.zw3rk.bean.sentry.event.IngestBatchCodec;
import com.zw3rk.bean.sentry.event.RawObject;
import com.zw3rk.bean.sentry.event.SentryEvent;
import com.zw3rk.bean.sentry.event.SentryEventCodec;
import com.zw3rk.bean.sentry.event.SentryPayload;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

final class IngestServerTest {

  private static byte[] h(int b, int n) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }

  private static byte[] eventRecord(long seq, SentryPayload p) {
    return SentryEventCodec.encode(
        new SentryEvent(
            SentryEvent.SCHEMA_VERSION,
            "ev-" + seq,
            "fra-01",
            "boot",
            seq,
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
            p));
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
  void ingestsBatchDurablyAndIsIdempotentOnRetry(@TempDir Path dir)
      throws IOException, InterruptedException {
    IngestConfig config = new IngestConfig("127.0.0.1", 0, dir, 64L << 20, "", 1000);
    try (IngestServer server =
        new IngestServer(
            config,
            new LocalFsObjectStore(config.objectRoot()),
            new JsonlMetadataSink(config.metadataFile()))) {
      server.start();
      int port = server.port();

      RawObject raw = new RawObject(RawObject.Kind.TX, h(0x55, 32), h(0x66, 120));
      byte[] batch =
          IngestBatchCodec.encode(
              new IngestBatch(
                  IngestBatch.SCHEMA_VERSION,
                  "fra-01",
                  "boot",
                  List.of(
                      eventRecord(0, new SentryPayload.TxIdSeen(h(1, 32), 10, "n2n", true)),
                      eventRecord(1, new SentryPayload.TxIdSeen(h(2, 32), 20, "n2n", false))),
                  List.of(raw.toCbor())));

      HttpResponse<String> first = post(port, batch);
      assertEquals(200, first.statusCode(), first.body());
      assertTrue(first.body().contains("\"events\":2"), first.body());
      assertTrue(first.body().contains("\"raw\":1"), first.body());

      // Metadata is durable (flushed before the 200) and the raw object stored at its key.
      assertEquals(2, Files.readAllLines(config.metadataFile()).size());
      assertTrue(Files.exists(config.objectRoot().resolve(raw.key())));
      assertEquals(2, server.eventsIngested());

      // A retry of the same batch is idempotent: events deduped, no double-write.
      HttpResponse<String> retry = post(port, batch);
      assertEquals(200, retry.statusCode());
      assertTrue(retry.body().contains("\"events\":0"), retry.body());
      assertTrue(retry.body().contains("\"deduped\":2"), retry.body());
      assertEquals(2, Files.readAllLines(config.metadataFile()).size(), "no duplicate jsonl lines");
    }
  }

  @Test
  @Timeout(30)
  void malformedBatchIs400(@TempDir Path dir) throws IOException, InterruptedException {
    IngestConfig config = new IngestConfig("127.0.0.1", 0, dir, 64L << 20, "", 1000);
    try (IngestServer server =
        new IngestServer(
            config,
            new LocalFsObjectStore(config.objectRoot()),
            new JsonlMetadataSink(config.metadataFile()))) {
      server.start();
      assertEquals(400, post(server.port(), new byte[] {0x01, 0x02, 0x03}).statusCode());
    }
  }

  @Test
  @Timeout(30)
  void requiresBearerTokenWhenConfigured(@TempDir Path dir)
      throws IOException, InterruptedException {
    IngestConfig config = new IngestConfig("127.0.0.1", 0, dir, 64L << 20, "s3cr3t", 1000);
    try (IngestServer server =
        new IngestServer(
            config,
            new LocalFsObjectStore(config.objectRoot()),
            new JsonlMetadataSink(config.metadataFile()))) {
      server.start();
      byte[] empty = IngestBatchCodec.encode(new IngestBatch(1, "s", "b", List.of(), List.of()));
      assertEquals(401, post(server.port(), empty).statusCode(), "no token → unauthorized");

      HttpResponse<String> ok =
          HttpClient.newHttpClient()
              .send(
                  HttpRequest.newBuilder(
                          URI.create("http://127.0.0.1:" + server.port() + "/v1/ingest/batch"))
                      .header("Authorization", "Bearer s3cr3t")
                      .POST(HttpRequest.BodyPublishers.ofByteArray(empty))
                      .build(),
                  HttpResponse.BodyHandlers.ofString());
      assertEquals(200, ok.statusCode(), "valid token → accepted");
    }
  }

  @Test
  @Timeout(30)
  void refusesUnauthenticatedNonLoopback(@TempDir Path dir) {
    // S2: a non-loopback bind with no token must refuse to start (loopback-only is the open path).
    IngestConfig open = new IngestConfig("0.0.0.0", 0, dir, 64L << 20, "", 1000);
    assertThrows(
        IllegalStateException.class,
        () ->
            new IngestServer(
                open,
                new LocalFsObjectStore(open.objectRoot()),
                new JsonlMetadataSink(open.metadataFile())));
  }
}
