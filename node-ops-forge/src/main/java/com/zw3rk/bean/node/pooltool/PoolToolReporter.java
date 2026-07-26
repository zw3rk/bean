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
package com.zw3rk.bean.node.pooltool;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * Reports this node's live tip to <a href="https://pooltool.io">PoolTool</a>'s public pool
 * tip/health dashboard — the native replacement for the external {@code cardano-cli}+{@code curl}
 * "sendmytip" systemd unit (zw3rk-bean-sendmytip). Bean already learns its own adopted tip on every
 * followed block (the {@code TipEvents} bus, #137); this reporter is fed that signal directly — it
 * never polls a socket or shells a CLI.
 *
 * <p><b>Wire contract</b> (reverse-engineered from the reference {@code sendmytip.sh}, <a
 * href="https://github.com/papacarp/pooltool.io/blob/master/sendmytip/shell/sendmytip.sh">
 * papacarp/pooltool.io</a>, and confirmed live): {@code POST https://api.pooltool.io/v0/sendstats}
 * with body
 *
 * <pre>{@code
 * {"apiKey":"<key>","poolId":"<hex>","data":{"nodeId":"<id>","version":"<ver>","at":"<iso8601>",
 *  "blockNo":<n>,"slotNo":<n>,"blockHash":"<hex>","platform":"<plat>"}}
 * }</pre>
 *
 * {@code poolId} is the pool's hex Blake2b-224 cold-key hash — the same identity {@code
 * NodeBootstrap.ownPoolIds}/{@code LeadershipScheduleEmitter} derive from the loaded {@code
 * PoolKeys}; {@code nodeId} is documented upstream as "reserved for future use", so an empty string
 * is a valid value.
 *
 * <p><b>Dedup + rate limiting.</b> Only a block-number change triggers a POST (mirrors the external
 * script's "only send when blockNo changes" — the reporter is invoked on every adopted tip, not on
 * a timer, so without this it would re-send an unchanged tip on every wakeup). PoolTool asks
 * integrators not to post more than once every 20s; {@link #DEFAULT_MIN_INTERVAL_MILLIS} enforces
 * that floor, and a run of HTTP failures (e.g. an unclaimed/invalid API key, observed live as
 * {@code "Unauthorized. You must provide a valid API key"}) backs the floor off exponentially so a
 * persistently-broken key does not spam pooltool.io or the node's own log on every block.
 *
 * <p><b>Fail-soft is the contract.</b> {@link #report} never throws — a transport error, timeout,
 * or non-2xx status is logged once and swallowed; the node/forge is never disrupted, and the very
 * next new block retries.
 *
 * <p><b>Thread-confinement, not synchronization.</b> A reporter is driven by exactly one consumer —
 * the neutral tip-event subscriber loop calls {@link #report} sequentially, never concurrently. The
 * dedup/backoff fields below are therefore plain (unsynchronized) instance state.
 */
public final class PoolToolReporter {

  /** The one real endpoint this reporter ever posts to. */
  public static final String DEFAULT_URL = "https://api.pooltool.io/v0/sendstats";

  /** PoolTool's documented courtesy floor: post at most once every 20 seconds. */
  static final long DEFAULT_MIN_INTERVAL_MILLIS = 20_000L;

  /** Per-request timeout for the production JDK transport. */
  private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(6);

  /** Upper bound on the exponential post-failure backoff, so a dead key never goes fully silent. */
  private static final long MAX_BACKOFF_MILLIS = Duration.ofMinutes(10).toMillis();

  private static final Map<String, String> HEADERS =
      Map.of("content-type", "application/json", "accept", "application/json");

  private static final HexFormat HEX = HexFormat.of();

  private final Transport transport;
  private final String url;
  private final String apiKey;
  private final String poolIdHex;
  private final String nodeId;
  private final String platform;
  private final String version;
  private final long minIntervalMillis;
  private final LongSupplier clock;

  // Thread-confined mutable state (see class javadoc): dedup by block number, plus the
  // rate-limit/backoff clock. Long.MIN_VALUE is the "nothing reported/attempted yet" sentinel.
  private long lastSeenBlockNo = Long.MIN_VALUE;
  private long lastAttemptMillis = Long.MIN_VALUE;
  private int consecutiveFailures = 0;

  /** One immutable HTTP request. */
  public record Request(String method, String url, Map<String, String> headers, String body) {
    public Request {
      Objects.requireNonNull(method, "method");
      Objects.requireNonNull(url, "url");
      headers = Map.copyOf(headers == null ? Map.of() : headers);
    }
  }

  /** HTTP status and response body. */
  public record Response(int statusCode, String body) {}

  /** Injectable HTTP seam for deterministic tests. */
  @FunctionalInterface
  public interface Transport {
    Response send(Request request) throws IOException, InterruptedException;
  }

  /**
   * The full-control constructor lets tests inject a fake {@link Transport}/clock without touching
   * the network. Production wiring should normally prefer {@link #create}.
   */
  public PoolToolReporter(
      Transport transport,
      String url,
      String apiKey,
      String poolIdHex,
      String nodeId,
      String platform,
      String version,
      long minIntervalMillis,
      LongSupplier clock) {
    this.transport = Objects.requireNonNull(transport, "transport");
    this.url = Objects.requireNonNull(url, "url");
    this.apiKey = requireNonBlank(apiKey, "apiKey");
    this.poolIdHex = requireNonBlank(poolIdHex, "poolIdHex");
    this.nodeId = nodeId == null ? "" : nodeId;
    this.platform = platform == null || platform.isBlank() ? "bean" : platform;
    this.version = version == null ? "unknown" : version;
    this.minIntervalMillis = Math.max(0, minIntervalMillis);
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /**
   * Production factory over the JDK {@link java.net.http.HttpClient}.
   *
   * @param apiKey the operator's PoolTool API key (required; from the pooltool.io profile page)
   * @param poolIdHex this pool's hex Blake2b-224 cold-key hash (required)
   * @param nodeId an optional node identifier PoolTool currently ignores; {@code null}/blank ⇒ ""
   * @param platform a free-text platform label (e.g. "bean"); {@code null}/blank ⇒ "bean"
   * @param version bean's own version string (e.g. {@code BuildVersion.gitShort()})
   */
  public static PoolToolReporter create(
      String apiKey, String poolIdHex, String nodeId, String platform, String version) {
    return new PoolToolReporter(
        jdkTransport(DEFAULT_TIMEOUT),
        DEFAULT_URL,
        apiKey,
        poolIdHex,
        nodeId,
        platform,
        version,
        DEFAULT_MIN_INTERVAL_MILLIS,
        System::currentTimeMillis);
  }

  private static Transport jdkTransport(Duration timeout) {
    HttpClient client =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    return request -> {
      HttpRequest.Builder builder =
          HttpRequest.newBuilder(URI.create(request.url())).timeout(timeout);
      request.headers().forEach(builder::header);
      HttpRequest.BodyPublisher body =
          request.body() == null
              ? HttpRequest.BodyPublishers.noBody()
              : HttpRequest.BodyPublishers.ofString(request.body(), StandardCharsets.UTF_8);
      builder.method(request.method(), body);
      HttpResponse<String> response =
          client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
      return new Response(response.statusCode(), response.body());
    };
  }

  /** This reporter's pool id (hex) — for wiring/log lines, never sent anywhere but pooltool.io. */
  public String poolIdHex() {
    return poolIdHex;
  }

  /**
   * Report a newly-adopted chain tip. A no-op (no POST issued) when {@code blockNo} is unchanged
   * from the last call — the external script's "only send when blockNo changes" — or while inside
   * the rate-limit/backoff floor. Never throws: any transport failure or non-2xx response is logged
   * and swallowed, so a broken/unclaimed API key can never disrupt the node or forge.
   *
   * @param blockNo the adopted block's height
   * @param slotNo the adopted block's slot
   * @param blockHash the adopted block's header hash
   * @param adoptedAtMillis wall-clock millis the tip was adopted (the payload's {@code at})
   */
  public void report(long blockNo, long slotNo, byte[] blockHash, long adoptedAtMillis) {
    if (blockNo == lastSeenBlockNo) {
      return; // dedup: only a NEW block triggers a POST
    }
    lastSeenBlockNo = blockNo;
    long now = clock.getAsLong();
    long floor = Math.max(minIntervalMillis, backoffMillis());
    if (lastAttemptMillis != Long.MIN_VALUE && now - lastAttemptMillis < floor) {
      return; // rate-limited / backing off from repeated failures — the next new block retries
    }
    lastAttemptMillis = now;
    String json =
        buildPayload(
            apiKey,
            poolIdHex,
            nodeId,
            platform,
            version,
            blockNo,
            slotNo,
            blockHash,
            adoptedAtMillis);
    try {
      Response r = transport.send(new Request("POST", url, HEADERS, json));
      if (r != null && r.statusCode() / 100 == 2) {
        consecutiveFailures = 0;
      } else {
        consecutiveFailures++;
        System.err.printf(
            "pooltool: sendstats block %d rejected (status=%d): %s%n",
            blockNo, r == null ? -1 : r.statusCode(), truncate(r == null ? null : r.body()));
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      consecutiveFailures++;
    } catch (RuntimeException | java.io.IOException e) {
      consecutiveFailures++;
      System.err.println("pooltool: sendstats block " + blockNo + " failed: " + e);
    }
  }

  /** Exponential backoff off {@link #minIntervalMillis}, capped, after N consecutive failures. */
  private long backoffMillis() {
    if (consecutiveFailures <= 0 || minIntervalMillis <= 0) {
      return 0; // a zero floor (e.g. a devnet/test config) means "no backoff", by design
    }
    long shift = Math.min(consecutiveFailures, 10); // avoid overflowing the shift
    long backoff = minIntervalMillis * (1L << shift);
    return backoff < 0 ? MAX_BACKOFF_MILLIS : Math.min(backoff, MAX_BACKOFF_MILLIS);
  }

  private static String truncate(String body) {
    if (body == null) {
      return "";
    }
    return body.length() > 200 ? body.substring(0, 200) + "…" : body;
  }

  private static String requireNonBlank(String value, String field) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(field + " must not be blank");
    }
    return value;
  }

  /** The exact JSON shape pooltool's {@code /v0/sendstats} expects — see the class javadoc. */
  static String buildPayload(
      String apiKey,
      String poolIdHex,
      String nodeId,
      String platform,
      String version,
      long blockNo,
      long slotNo,
      byte[] blockHash,
      long atMillis) {
    String at = Instant.ofEpochMilli(atMillis).toString();
    String hashHex = HEX.formatHex(blockHash);
    return "{\"apiKey\":\""
        + escape(apiKey)
        + "\",\"poolId\":\""
        + escape(poolIdHex)
        + "\",\"data\":{\"nodeId\":\""
        + escape(nodeId)
        + "\",\"version\":\""
        + escape(version)
        + "\",\"at\":\""
        + at
        + "\",\"blockNo\":"
        + blockNo
        + ",\"slotNo\":"
        + slotNo
        + ",\"blockHash\":\""
        + hashHex
        + "\",\"platform\":\""
        + escape(platform)
        + "\"}}";
  }

  /** Minimal JSON string escaping — quote/backslash/control chars. No dependency needed. */
  private static String escape(String s) {
    StringBuilder out = new StringBuilder(s.length() + 8);
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"' -> out.append("\\\"");
        case '\\' -> out.append("\\\\");
        case '\n' -> out.append("\\n");
        case '\r' -> out.append("\\r");
        case '\t' -> out.append("\\t");
        default -> {
          if (c < 0x20) {
            out.append(String.format("\\u%04x", (int) c));
          } else {
            out.append(c);
          }
        }
      }
    }
    return out.toString();
  }
}
