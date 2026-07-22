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
package com.zw3rk.bean.node.forkoracle;

import com.zw3rk.bean.commons.json.BoundedJson;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A client for the passive fork oracle's {@code GET /v1/chain} endpoint — the sentry fleet's
 * windowed view of recently observed blocks and forks, keyed by network. This is the shared
 * foundation two later consumers (a {@code diverge} CLI and a {@code SentryAdoptionOracle}) both
 * need: fetch the window over HTTP and parse it into a {@link ChainSnapshot}.
 *
 * <p><b>Endpoint (verified live):</b> {@code GET
 * https://sentry-api.kalxas.com/v1/chain?network=<net>&minutes=<1..360>} with header {@code
 * Authorization: Basic a2FseGFzOmJldGE=} (decodes to {@code kalxas:beta} — a beta-gate literal, not
 * a secret).
 *
 * <p><b>Testability.</b> All I/O goes through the injected {@link Transport} seam, mirroring {@code
 * ForgeAdoptionOracle}'s style: tests supply a canned response and never touch the network.
 * Production uses {@link #jdkTransport()} over {@link HttpClient}.
 *
 * <p>Stateless and safe to share across threads.
 */
public final class SentryChainClient {

  /** The production base URL (verified live). */
  public static final String DEFAULT_BASE_URL = "https://sentry-api.kalxas.com";

  /**
   * The beta-gate {@code Authorization} header value ({@code kalxas:beta} base64-encoded) used when
   * {@code SENTRY_API_BASIC_AUTH} is unset. Not a secret — the endpoint is a beta gate, not an
   * access control.
   */
  public static final String DEFAULT_AUTH_HEADER = "Basic a2FseGFzOmJldGE=";

  /**
   * The environment variable that overrides {@link #DEFAULT_AUTH_HEADER} in {@link #defaults()}.
   */
  public static final String AUTH_ENV_VAR = "SENTRY_API_BASIC_AUTH";

  private static final int MIN_MINUTES = 1;
  private static final int MAX_MINUTES = 360;

  // Defaults comfortably cover a /v1/chain window (a few hundred blocks/forks, tens of KB) with
  // headroom; untrusted-network JSON still goes through BoundedJson's hard limits.
  private static final BoundedJson.Limits LIMITS = BoundedJson.Limits.defaults();

  private final String baseUrl;
  private final String basicAuthHeader;
  private final Transport transport;

  public SentryChainClient(String baseUrl, String basicAuthHeader, Transport transport) {
    this.baseUrl = Objects.requireNonNull(baseUrl, "baseUrl");
    this.basicAuthHeader = Objects.requireNonNull(basicAuthHeader, "basicAuthHeader");
    this.transport = Objects.requireNonNull(transport, "transport");
  }

  /**
   * The production client: {@link #DEFAULT_BASE_URL}, the auth header from {@link #AUTH_ENV_VAR}
   * (falling back to {@link #DEFAULT_AUTH_HEADER}), and {@link #jdkTransport()}.
   */
  public static SentryChainClient defaults() {
    String env = System.getenv(AUTH_ENV_VAR);
    String auth = (env == null || env.isBlank()) ? DEFAULT_AUTH_HEADER : env;
    return new SentryChainClient(DEFAULT_BASE_URL, auth, jdkTransport());
  }

  /**
   * Fetches and parses the {@code /v1/chain} window for {@code network} over the last {@code
   * minutes} minutes. {@code minutes} is clamped to {@code [1, 360]} (the endpoint's accepted
   * range) rather than rejected — a caller-supplied out-of-range value is a minor misuse, not a
   * fetch failure.
   *
   * @throws SentryChainException on a transport failure, a non-200 response (the {@link
   *     #jdkTransport()} implementation turns those into a thrown {@link IOException}), or a
   *     malformed / unexpected-shape response body. Callers decide how to fail-soft — this method
   *     never swallows an error into an empty snapshot.
   */
  public ChainSnapshot fetch(String network, int minutes) throws SentryChainException {
    Objects.requireNonNull(network, "network");
    int clampedMinutes = Math.max(MIN_MINUTES, Math.min(MAX_MINUTES, minutes));
    URI uri =
        URI.create(
            baseUrl
                + "/v1/chain?network="
                + URLEncoder.encode(network, StandardCharsets.UTF_8)
                + "&minutes="
                + clampedMinutes);
    String body;
    try {
      body = transport.get(uri, Map.of("Authorization", basicAuthHeader));
    } catch (IOException e) {
      throw new SentryChainException("failed to fetch " + uri, e);
    }
    try {
      return parse(body);
    } catch (RuntimeException e) {
      // Covers BoundedJson.BoundedJsonException (malformed JSON) and the IllegalArgumentException
      // the require*/optional* helpers below throw on an unexpected shape (missing/wrong-typed
      // field) — both are "this response can't be trusted", so both map to SentryChainException.
      throw new SentryChainException(
          "failed to parse /v1/chain response for network=" + network, e);
    }
  }

  // ------------------------------------------------------------------------------------------- //
  // Parsing — BoundedJson.parse yields Map / List / String / Long / Double / Boolean / null.     //
  // ------------------------------------------------------------------------------------------- //

  private static ChainSnapshot parse(String json) {
    Object root = BoundedJson.parse(json, LIMITS);
    if (!(root instanceof Map<?, ?> m)) {
      throw new IllegalArgumentException("expected a JSON object at the top level");
    }
    String network = requireString(m, "network");
    int settleDepth = Math.toIntExact(requireLong(m, "settle_depth"));
    List<ChainBlock> blocks = parseBlocks(requireList(m, "blocks"));
    List<ForkBranch> forks = parseForks(requireList(m, "forks"));
    return new ChainSnapshot(network, settleDepth, blocks, forks);
  }

  private static List<ChainBlock> parseBlocks(List<?> raw) {
    List<ChainBlock> out = new ArrayList<>(raw.size());
    for (Object o : raw) {
      Map<?, ?> bm = requireObject(o, "blocks[]");
      out.add(
          new ChainBlock(
              requireString(bm, "block_hash"),
              requireString(bm, "prev_hash"),
              requireStringLong(bm, "slot_no"),
              requireStringLong(bm, "block_no"),
              requireString(bm, "pool_id"),
              requireStringLong(bm, "first_seen_ns"),
              Math.toIntExact(requireLong(bm, "sensors")),
              requireLong(bm, "body_size"),
              optionalString(bm, "ticker"),
              optionalString(bm, "pool_name")));
    }
    return out;
  }

  private static List<ForkBranch> parseForks(List<?> raw) {
    List<ForkBranch> out = new ArrayList<>(raw.size());
    for (Object o : raw) {
      Map<?, ?> fm = requireObject(o, "forks[]");
      out.add(
          new ForkBranch(
              requireString(fm, "fork_anchor"),
              requireString(fm, "branch_tip"),
              ForkBranch.parseRole(optionalString(fm, "role"))));
    }
    return out;
  }

  private static Map<?, ?> requireObject(Object o, String where) {
    if (!(o instanceof Map<?, ?> m)) {
      throw new IllegalArgumentException("expected an object at " + where);
    }
    return m;
  }

  private static String requireString(Map<?, ?> m, String key) {
    Object v = m.get(key);
    if (!(v instanceof String s)) {
      throw new IllegalArgumentException("expected string field '" + key + "', got: " + v);
    }
    return s;
  }

  /** Like {@link #requireString} but tolerant of an absent/null key — the wire uses {@code ""}. */
  private static String optionalString(Map<?, ?> m, String key) {
    Object v = m.get(key);
    if (v == null) {
      return "";
    }
    if (!(v instanceof String s)) {
      throw new IllegalArgumentException("expected string field '" + key + "', got: " + v);
    }
    return s;
  }

  /** Parses a numeric-string field ({@code slot_no}/{@code block_no}/{@code first_seen_ns}). */
  private static long requireStringLong(Map<?, ?> m, String key) {
    String s = requireString(m, key);
    try {
      return Long.parseLong(s);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("field '" + key + "' is not a numeric string: " + s, e);
    }
  }

  /** Reads a JSON-number field ({@link Long} or {@link Double}, per {@link BoundedJson}). */
  private static long requireLong(Map<?, ?> m, String key) {
    Object v = m.get(key);
    if (v instanceof Long l) {
      return l;
    }
    if (v instanceof Double d) {
      return d.longValue();
    }
    throw new IllegalArgumentException("expected numeric field '" + key + "', got: " + v);
  }

  private static List<?> requireList(Map<?, ?> m, String key) {
    Object v = m.get(key);
    if (!(v instanceof List<?> l)) {
      throw new IllegalArgumentException("expected array field '" + key + "', got: " + v);
    }
    return l;
  }

  // ------------------------------------------------------------------------------------------- //
  // The injectable HTTP seam.                                                                    //
  // ------------------------------------------------------------------------------------------- //

  /**
   * The injectable transport: perform one GET. Implementations must throw {@link IOException} on
   * any non-success outcome — a network failure, timeout, <b>or non-200 status</b> (the {@link
   * #jdkTransport()} implementation checks the status itself, since a bare {@code String} return
   * carries no status code) — so {@link #fetch(String, int)} can map every failure mode uniformly
   * to {@link SentryChainException}.
   */
  @FunctionalInterface
  public interface Transport {
    String get(URI uri, Map<String, String> headers) throws IOException;
  }

  /**
   * A production {@link Transport} over the JDK {@link HttpClient}. The only place that touches the
   * real network.
   */
  public static Transport jdkTransport() {
    HttpClient client =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    return (uri, headers) -> {
      HttpRequest.Builder b = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).GET();
      headers.forEach(b::header);
      HttpResponse<String> resp;
      try {
        resp = client.send(b.build(), HttpResponse.BodyHandlers.ofString());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IOException("interrupted while fetching " + uri, e);
      }
      if (resp.statusCode() != 200) {
        throw new IOException("HTTP " + resp.statusCode() + " fetching " + uri);
      }
      return resp.body();
    };
  }
}
