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

import com.zw3rk.bean.sentry.event.BodyKeys;
import com.zw3rk.bean.sentry.event.CborEventLog;
import com.zw3rk.bean.sentry.event.SentryPayload;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * The GLOBAL_DEDUP enricher: in that profile the captured bodies live in R2 (not the ingest's local
 * store), so this replays the ingest's {@code events.cbor.log}, and for each {@code
 * block_body_seen} / {@code tx_body_seen} fetches the raw CBOR from the coordinator's public {@code
 * GET /v1/bodies/<network>/<kind>/<id>} (the event carries its {@code rawObjectKey}), then reuses
 * {@link BlockEnricher}/{@link TxEnricher} to write {@code block_contents.jsonl} / {@code
 * tx_identity.jsonl}.
 *
 * <p>A {@code processed.txt} ledger (keyed by {@code rawObjectKey}) makes passes incremental +
 * idempotent; a body not yet in R2 (fetch miss) is left unmarked and retried next pass. The body
 * fetcher is injected so the orchestration is unit-testable without a live coordinator.
 */
public final class CoordinatorEnricher implements Enricher {

  /**
   * Resolves a body by its {@code <network>/<kind>/<id>} key suffix; empty ⇒ not (yet) available.
   */
  public interface BodyFetcher extends Function<String, Optional<byte[]>> {}

  private final Path eventLog;
  private final Path blockOut;
  private final Path txOut;
  private final Path processedFile;
  private final BodyFetcher fetcher;
  private final Set<String> processed = new HashSet<>();

  public CoordinatorEnricher(Path dataDir, Path outDir, BodyFetcher fetcher) {
    this.eventLog = dataDir.resolve("events.cbor.log");
    try {
      Files.createDirectories(outDir);
    } catch (IOException e) {
      throw new UncheckedIOException("creating enricher out dir " + outDir, e);
    }
    this.blockOut = outDir.resolve("block_contents.jsonl");
    this.txOut = outDir.resolve("tx_identity.jsonl");
    this.processedFile = outDir.resolve("processed.txt");
    this.fetcher = fetcher;
    loadProcessed();
  }

  /**
   * Replay the event log; fetch + enrich each not-yet-seen body. Returns how many were enriched.
   */
  public synchronized int enrichOnce() {
    if (!Files.exists(eventLog)) {
      return 0;
    }
    int[] n = {0};
    CborEventLog.replay(
        eventLog,
        event -> {
          switch (event.payload()) {
            case SentryPayload.BlockBodySeen b -> {
              if (enrichBody(b.rawObjectKey(), hex(b.blockCborSha256()), true)) {
                n[0]++;
              }
            }
            case SentryPayload.TxBodySeen t -> {
              if (enrichBody(t.rawObjectKey(), hex(t.txCborSha256()), false)) {
                n[0]++;
              }
            }
            default -> {
              /* not a body event */
            }
          }
        });
    return n[0];
  }

  private boolean enrichBody(String rawObjectKey, String contentSha, boolean isBlock) {
    if (rawObjectKey == null || rawObjectKey.isBlank() || processed.contains(rawObjectKey)) {
      return false;
    }
    Optional<String> suffix = keySuffix(rawObjectKey);
    if (suffix.isEmpty()) {
      return false;
    }
    Optional<byte[]> body = fetcher.apply(suffix.get());
    if (body.isEmpty()) {
      return false; // not in R2 yet (or fetch failed) — leave unmarked, retry next pass
    }
    if (isBlock) {
      Optional<BlockContents> contents = BlockEnricher.enrich(contentSha, body.get());
      if (contents.isEmpty()) {
        return false; // non-Conway / undecodable — leave unmarked to retry
      }
      appendLine(blockOut, contents.get().toJson());
    } else {
      appendLine(txOut, TxEnricher.enrich(contentSha, body.get()).toJson());
    }
    markProcessed(rawObjectKey);
    return true;
  }

  /**
   * {@code raw/<network>/<tx|block>/<64-lowercase-hex>} → the coordinator path suffix {@code
   * <network>/<kind>/<id>}.
   */
  static Optional<String> keySuffix(String rawObjectKey) {
    return BodyKeys.publicSuffixForStoreKey(rawObjectKey);
  }

  /**
   * Production fetcher: GET {@code <coordinatorUrl>/v1/bodies/<suffix>} → bytes (404/err ⇒ empty).
   */
  public static BodyFetcher httpFetcher(String coordinatorUrl) {
    String base = coordinatorUrl.endsWith("/") ? coordinatorUrl : coordinatorUrl + "/";
    HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    return suffix -> {
      try {
        HttpRequest req =
            HttpRequest.newBuilder(URI.create(base + "v1/bodies/" + suffix))
                .timeout(Duration.ofSeconds(20))
                .GET()
                .build();
        HttpResponse<byte[]> resp = client.send(req, HttpResponse.BodyHandlers.ofByteArray());
        return resp.statusCode() == 200 ? Optional.of(resp.body()) : Optional.empty();
      } catch (IOException | InterruptedException e) {
        if (e instanceof InterruptedException) {
          Thread.currentThread().interrupt();
        }
        return Optional.empty(); // transient — retried next pass
      }
    };
  }

  private void loadProcessed() {
    if (Files.exists(processedFile)) {
      try {
        processed.addAll(Files.readAllLines(processedFile));
      } catch (IOException e) {
        throw new UncheckedIOException("reading " + processedFile, e);
      }
    }
  }

  private void markProcessed(String key) {
    processed.add(key);
    appendLine(processedFile, key);
  }

  private static void appendLine(Path file, String line) {
    try {
      Files.write(
          file,
          (line + "\n").getBytes(StandardCharsets.UTF_8),
          StandardOpenOption.CREATE,
          StandardOpenOption.APPEND);
    } catch (IOException e) {
      throw new UncheckedIOException("appending to " + file, e);
    }
  }

  private static String hex(byte[] b) {
    return HexFormat.of().formatHex(b);
  }

  /** Bodies enriched so far (for the service log). */
  public synchronized int processedCount() {
    return processed.size();
  }
}
