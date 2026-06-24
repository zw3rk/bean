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

import com.zw3rk.bean.sentry.event.SentryEvent;
import com.zw3rk.bean.sentry.event.SentryPayload;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Objects;

/**
 * A best-effort {@link MetadataSink} that PUSHES each {@code block_header_seen} sighting straight
 * into the observatory's live-chain streaming hub (the Cloudflare Worker, ADR-0026 §B-v3 #20). The
 * hub folds the block into its window and broadcasts a sub-second {@code update} to connected
 * clients (poll-free), so a block appears on the spine almost the instant a sensor first sees it.
 *
 * <p><b>Latency, not truth — the push is approximate-but-fast; the poll is accurate.</b> This sink
 * carries {@code sensors=1}: it reports <em>this</em> sensor's first sighting only, with this
 * event's {@code observed_at_unix_nanos} as {@code first_seen_ns}. It exists purely to minimise
 * latency. The hub's periodic ClickHouse poll RECONCILES the true aggregate — {@code
 * uniqExact(sensors)} and {@code min(first_seen)} across <em>all</em> sensors — within its poll
 * interval. The hub dedups by {@code block_hash}, so many sensors pushing the same block is
 * harmless: only the first push of a hash changes the broadcast layout; later pushes (and the
 * eventual poll) refine the count/timestamp.
 *
 * <p><b>Fire-and-forget / never on the hot path.</b> The POST is issued asynchronously via {@link
 * HttpClient#sendAsync} and we never wait on it, so the ingest request thread is not blocked by hub
 * latency. Every error is swallowed (mirroring {@link ClickHouseSink}'s error handling and the
 * Telegram-alert path): a hub blip, a non-2xx, an I/O failure, or a malformed event must never
 * affect ingestion. {@link #flush} and {@link #close} are no-ops beyond best-effort client
 * teardown — there is nothing to make durable here (the durable record is the local
 * {@code events.jsonl}/CBOR log and ClickHouse).
 *
 * <p>Non-{@code block_header_seen} events are ignored (no POST).
 */
public final class ChainHubPushSink implements MetadataSink {

  private final HttpClient http;
  private final String baseUrl;
  private final String bearer;

  /**
   * Build a sink with a default async HTTP client.
   *
   * @param baseUrl the hub base URL, e.g. {@code https://sentry-api.kalxas.com} (trailing slashes
   *     trimmed)
   * @param token the {@code STREAM_INGEST_TOKEN} bearer token
   */
  public ChainHubPushSink(String baseUrl, String token) {
    this(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(), baseUrl, token);
  }

  /** As above but with an injected {@link HttpClient} (tests point it at a stub server). */
  public ChainHubPushSink(HttpClient http, String baseUrl, String token) {
    this.http = Objects.requireNonNull(http, "http");
    this.baseUrl = Objects.requireNonNull(baseUrl, "baseUrl").replaceAll("/+$", "");
    this.bearer = token == null ? "" : token;
  }

  @Override
  public void accept(SentryEvent event) {
    // LATENCY path only: push the first sighting of a header. Everything here is best-effort and
    // must never throw — a hub problem cannot be allowed to disturb ingestion.
    try {
      if (!(event.payload() instanceof SentryPayload.BlockHeaderSeen h)) {
        return; // not a block_header_seen — nothing to push
      }
      String body = chainBlockRow(h, event.observedAtUnixNanos());
      URI uri =
          URI.create(
              baseUrl
                  + "/v1/stream/ingest?network="
                  + URLEncoder.encode(
                      event.network() == null ? "" : event.network(), StandardCharsets.UTF_8));
      HttpRequest req =
          HttpRequest.newBuilder(uri)
              .timeout(Duration.ofSeconds(5))
              .header("Authorization", "Bearer " + bearer)
              .header("Content-Type", "application/json")
              .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
              .build();
      // Fire-and-forget: do not block the ingest thread, and swallow any async failure so a hub
      // blip never propagates. The returned future is intentionally discarded.
      http.sendAsync(req, HttpResponse.BodyHandlers.discarding())
          .exceptionally(t -> null); // swallow async transport errors
    } catch (RuntimeException ignored) {
      // Swallow anything synchronous (bad URI, encoding, etc.). Best-effort: never disturb ingest.
    }
  }

  /**
   * Render the hub's {@code ChainBlockRow} JSON for one header sighting. {@code pool_id} is the
   * block issuer's vkey hash; {@code first_seen_ns} is this event's observe time (a string, as the
   * hub expects a 64-bit nanos value); {@code sensors=1} marks a single first-sighting (see the
   * class comment on latency-vs-reconciliation). Hashes render as lower-case hex, matching {@link
   * com.zw3rk.bean.sentry.event.SentryEventJson}.
   */
  private static String chainBlockRow(SentryPayload.BlockHeaderSeen h, long firstSeenNanos) {
    HexFormat hex = HexFormat.of();
    StringBuilder b = new StringBuilder(256);
    b.append('{');
    b.append("\"block_hash\":").append(quote(hex.formatHex(h.blockHash())));
    b.append(",\"prev_hash\":").append(quote(hex.formatHex(h.prevHash())));
    b.append(",\"slot_no\":").append(h.slotNo());
    b.append(",\"block_no\":").append(h.blockNo());
    b.append(",\"pool_id\":").append(quote(hex.formatHex(h.issuerVkeyHash())));
    // first_seen_ns travels as a string: a 64-bit nanos value is past JS Number's safe-integer
    // range, so the hub keeps it lossless as a decimal string.
    b.append(",\"first_seen_ns\":").append(quote(Long.toString(firstSeenNanos)));
    b.append(",\"sensors\":").append(1);
    b.append(",\"body_size\":").append(h.bodySize()); // → fullness (0 from a sensor predating the field)
    b.append('}');
    return b.toString();
  }

  /** Minimal JSON string quoting (hex + decimal payloads only — no control chars expected). */
  private static String quote(String s) {
    return "\"" + s + "\"";
  }

  @Override
  public void flush() {
    // Nothing to make durable: pushes are fire-and-forget for latency; the durable record lives in
    // the local feeds and ClickHouse, which the hub's poll reconciles against.
  }

  @Override
  public void close() {
    try {
      http.close();
    } catch (RuntimeException ignored) {
      // Best-effort teardown — a close failure must not disturb shutdown of the other sinks.
    }
  }
}
