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
package com.zw3rk.bean.sentry.enricher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.sentry.event.CborEventLog;
import com.zw3rk.bean.sentry.event.SentryEvent;
import com.zw3rk.bean.sentry.event.SentryEventCodec;
import com.zw3rk.bean.sentry.event.SentryPayload;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The GLOBAL_DEDUP enricher: event-log → coordinator fetch → enrich + idempotency (no live HTTP).
 */
final class CoordinatorEnricherTest {

  @Test
  void keySuffixAcceptsOnlyStrictRawBodyKeys() {
    String id = "ab".repeat(32);
    assertEquals(
        Optional.of("preview/tx/" + id), CoordinatorEnricher.keySuffix("raw/preview/tx/" + id));
    assertEquals(Optional.empty(), CoordinatorEnricher.keySuffix("raw/preview/tx/abcd"));
    assertEquals(Optional.empty(), CoordinatorEnricher.keySuffix("preview/tx/" + id));
  }

  @Test
  void fetchesAndEnrichesABodyEventThenSkipsItOnReplay(@TempDir Path tmp) throws Exception {
    Path data = Files.createDirectories(tmp.resolve("data"));
    byte[] txId = new byte[32];
    Arrays.fill(txId, (byte) 0xAB);
    byte[] sha = new byte[32];
    Arrays.fill(sha, (byte) 0xCD);
    String idHex = HexFormat.of().formatHex(txId);
    String rawKey = "raw/preview/tx/" + idHex;

    // A synthetic events.cbor.log with one tx_body_seen (the body lives in R2, not locally).
    SentryEvent event =
        new SentryEvent(
            SentryEvent.SCHEMA_VERSION,
            "evt-1",
            "sensor",
            "boot",
            1L,
            1_780_000_000_000_000_000L,
            1L,
            0L,
            "conn",
            "hmac",
            "default",
            "preview",
            2L,
            "global-dedup",
            "bean-sentry/test",
            new SentryPayload.TxBodySeen(
                txId, sha, 3L, SentryPayload.VerifyStatus.OK, rawKey, "OK"));
    try (FileChannel ch =
        FileChannel.open(
            data.resolve("events.cbor.log"),
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.APPEND)) {
      CborEventLog.append(ch, SentryEventCodec.encode(event));
    }

    // Mock coordinator: serves bytes for the tx's key suffix only (tx enrichment tolerates any
    // bytes,
    // recording decoded=false for garbage — so we exercise the full fetch→enrich→write→ledger
    // path).
    Map<String, byte[]> r2 = Map.of("preview/tx/" + idHex, new byte[] {1, 2, 3});
    CoordinatorEnricher.BodyFetcher fetcher = s -> Optional.ofNullable(r2.get(s));

    Path out = tmp.resolve("out");
    CoordinatorEnricher enricher = new CoordinatorEnricher(data, out, fetcher);

    assertEquals(1, enricher.enrichOnce(), "fetched + enriched the one body");
    assertEquals(
        1, Files.readAllLines(out.resolve("tx_identity.jsonl")).size(), "one tx_identity row");
    assertEquals(1, enricher.processedCount());
    assertEquals(0, enricher.enrichOnce(), "idempotent — the body is already in the ledger");
  }

  @Test
  void leavesAnUnavailableBodyUnmarkedToRetry(@TempDir Path tmp) throws Exception {
    Path data = Files.createDirectories(tmp.resolve("data"));
    byte[] id = new byte[32];
    Arrays.fill(id, (byte) 0x11);
    SentryEvent event =
        new SentryEvent(
            SentryEvent.SCHEMA_VERSION,
            "e",
            "s",
            "b",
            1L,
            1L,
            1L,
            0L,
            "c",
            "h",
            "default",
            "preview",
            2L,
            "global-dedup",
            "v",
            new SentryPayload.TxBodySeen(
                id,
                id,
                1L,
                SentryPayload.VerifyStatus.OK,
                "raw/preview/tx/" + HexFormat.of().formatHex(id),
                "OK"));
    try (FileChannel ch =
        FileChannel.open(
            data.resolve("events.cbor.log"),
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.APPEND)) {
      CborEventLog.append(ch, SentryEventCodec.encode(event));
    }
    // Fetcher returns nothing (body not yet in R2).
    CoordinatorEnricher enricher =
        new CoordinatorEnricher(data, tmp.resolve("out"), s -> Optional.empty());
    assertEquals(0, enricher.enrichOnce(), "no body available → nothing enriched");
    assertEquals(0, enricher.processedCount(), "and not marked processed — it will retry");
  }

  @Test
  void malformedRawObjectKeyDoesNotFetch(@TempDir Path tmp) throws Exception {
    Path data = Files.createDirectories(tmp.resolve("data"));
    byte[] id = new byte[32];
    Arrays.fill(id, (byte) 0x22);
    SentryEvent event =
        new SentryEvent(
            SentryEvent.SCHEMA_VERSION,
            "bad-key",
            "s",
            "b",
            1L,
            1L,
            1L,
            0L,
            "c",
            "h",
            "default",
            "preview",
            2L,
            "global-dedup",
            "v",
            new SentryPayload.TxBodySeen(
                id, id, 1L, SentryPayload.VerifyStatus.OK, "raw/preview/tx/abcd", "OK"));
    try (FileChannel ch =
        FileChannel.open(
            data.resolve("events.cbor.log"),
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.APPEND)) {
      CborEventLog.append(ch, SentryEventCodec.encode(event));
    }
    List<String> fetched = new ArrayList<>();
    CoordinatorEnricher enricher =
        new CoordinatorEnricher(
            data,
            tmp.resolve("out"),
            s -> {
              fetched.add(s);
              return Optional.empty();
            });

    assertEquals(0, enricher.enrichOnce());
    assertTrue(fetched.isEmpty(), "malformed key must not reach the coordinator fetcher");
  }
}
