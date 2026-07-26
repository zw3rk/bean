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
package com.zw3rk.bean.node.forge;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * An <b>authoritative on-chain adoption verdict source</b> (task #150): given a block we forged —
 * its {@code (network, blockNo, forgedHashHex)} — it asks the <em>real</em> chain whether that hash
 * actually settled, and returns {@link AdoptionStatus#ADOPTED} / {@link AdoptionStatus#ORPHANED} /
 * {@link AdoptionStatus#UNKNOWN}.
 *
 * <p><b>Why this exists.</b> The follow-back {@code ForgeAdoptionTracker} is proven broken — it
 * read the verdict off a signal that never re-delivered on a stranded producer, so it reported ~0%
 * adoption where the true rates are preprod ~80% / preview ~46% / leios ~7%. This oracle sidesteps
 * that by consulting an external, unbiased view of the settled chain:
 *
 * <ul>
 *   <li><b>preprod / preview / mainnet → Koios.</b> {@code POST /block_info} with body {@code
 *       {"_block_hashes":["<hash>"]}}; a {@code block_height} in the JSON response ⇒ ADOPTED, a
 *       well-formed empty result ⇒ ORPHANED.
 *   <li><b>leios (magic-164) → KleioScan.</b> {@code GET /api/musashi/blocks/<blockNo>} (the API
 *       network id was renamed {@code leios} → {@code musashi} at the testnet respin); if the
 *       canonical block at that height has {@code hash == forgedHash} ⇒ ADOPTED (it landed), else ⇒
 *       ORPHANED.
 * </ul>
 *
 * <p><b>Fail-soft is the contract.</b> Every HTTP error, timeout, rate-limit (429), 5xx, or
 * malformed body resolves to {@link AdoptionStatus#UNKNOWN} — <em>never</em> ORPHANED. A wrong
 * ORPHANED is precisely the bug being fixed, so ambiguity is surfaced honestly rather than folded
 * into a false negative.
 *
 * <p><b>Testability.</b> All I/O goes through the injected {@link Transport} seam ({@code (request)
 * -> response}); tests supply canned responses and never touch the network. Production uses {@link
 * #jdkTransport(Duration)} over {@link java.net.http.HttpClient}. No heavy HTTP/JSON dependency is
 * pulled in — the response is matched with a tiny hand JSON check in the codebase style.
 *
 * <p>This is the shared verdict primitive for the tracker fix, the report pipeline, and monitoring.
 * Implementations are stateless and safe to share across threads.
 */
public interface ForgeAdoptionOracle {

  /**
   * The authoritative verdict for a block we forged at {@code blockNo} with hash {@code
   * forgedHashHex} (hex, optionally {@code 0x}-prefixed, any case). Fail-soft: returns {@link
   * AdoptionStatus#UNKNOWN} for a {@code null}/blank hash or any non-authoritative outcome.
   */
  AdoptionStatus verdict(long blockNo, String forgedHashHex);

  // ------------------------------------------------------------------------------------------- //
  // The injectable HTTP seam. Deliberately tiny + dependency-free so tests can drive it directly.
  // //
  // ------------------------------------------------------------------------------------------- //

  /** One HTTP request the oracle needs to issue. Immutable; header keys are lower-cased. */
  record Request(String method, String url, Map<String, String> headers, String body) {
    public Request {
      Objects.requireNonNull(method, "method");
      Objects.requireNonNull(url, "url");
      headers = Map.copyOf(headers == null ? Map.of() : headers);
    }

    /** A GET with no body. */
    static Request get(String url) {
      return new Request("GET", url, Map.of(), null);
    }

    /** A JSON POST ({@code content-type: application/json}). */
    static Request postJson(String url, String body) {
      return new Request("POST", url, Map.of("content-type", "application/json"), body);
    }
  }

  /** The response to a {@link Request}: an HTTP status and a (possibly {@code null}) body. */
  record Response(int statusCode, String body) {}

  /**
   * The injectable transport: perform one exchange. Implementations may throw {@link IOException} /
   * {@link InterruptedException} on a network failure or timeout — the oracle maps those (and any
   * other exception) to {@link AdoptionStatus#UNKNOWN}, with bounded retries first.
   */
  @FunctionalInterface
  interface Transport {
    Response send(Request request) throws IOException, InterruptedException;
  }

  /**
   * A production {@link Transport} over the JDK {@link HttpClient} with the given per-request
   * timeout (and a 10s connect timeout). No redirects are followed. This is the only place that
   * touches the real network.
   */
  static Transport jdkTransport(Duration requestTimeout) {
    HttpClient client =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    return request -> {
      HttpRequest.Builder b =
          HttpRequest.newBuilder(URI.create(request.url())).timeout(requestTimeout);
      request.headers().forEach(b::header);
      HttpRequest.BodyPublisher body =
          request.body() == null
              ? HttpRequest.BodyPublishers.noBody()
              : HttpRequest.BodyPublishers.ofString(request.body(), StandardCharsets.UTF_8);
      b.method(request.method(), body);
      HttpResponse<String> resp = client.send(b.build(), HttpResponse.BodyHandlers.ofString());
      return new Response(resp.statusCode(), resp.body());
    };
  }

  // -------------------------------------------------------------------------- //
  // Dispatch by network. preprod/preview/mainnet -> Koios; leios -> KleioScan.  //
  // -------------------------------------------------------------------------- //

  /** Default retry budget: the initial attempt plus two retries. */
  int DEFAULT_ATTEMPTS = 3;

  /** Default pause between retries — gentle on public rate limits. */
  Duration DEFAULT_BACKOFF = Duration.ofMillis(500);

  /** Default per-request timeout for the production transport. */
  Duration DEFAULT_TIMEOUT = Duration.ofSeconds(6);

  /**
   * The oracle for {@code network}, using the given {@link Transport} and default retry budget. The
   * network is the same short name the forge uses ({@code preprod}, {@code preview}, {@code
   * mainnet}, {@code leios}); an unknown name is rejected.
   */
  static ForgeAdoptionOracle forNetwork(String network, Transport transport) {
    return forNetwork(network, transport, DEFAULT_ATTEMPTS, DEFAULT_BACKOFF);
  }

  /** As {@link #forNetwork(String, Transport)} but with an explicit attempt budget and backoff. */
  static ForgeAdoptionOracle forNetwork(
      String network, Transport transport, int attempts, Duration backoff) {
    Objects.requireNonNull(transport, "transport");
    String key = network == null ? "" : network.trim().toLowerCase(Locale.ROOT);
    return switch (key) {
      case "preprod" ->
          new KoiosAdoptionOracle(
              "https://preprod.koios.rest/api/v1", transport, attempts, backoff);
      case "preview" ->
          new KoiosAdoptionOracle(
              "https://preview.koios.rest/api/v1", transport, attempts, backoff);
      case "mainnet" ->
          new KoiosAdoptionOracle("https://api.koios.rest/api/v1", transport, attempts, backoff);
      case "leios", "musashi" ->
          // WP13: KleioScan renamed the API network id leios → musashi at the testnet respin (the
          // old /api/leios/* path 404s as unknown_network). The path segment is a parameter so the
          // next rename is a one-line mapping change here, not another hardcode hunt.
          new KleioScanAdoptionOracle(
              "https://kleioscan.com", "musashi", transport, attempts, backoff);
      default -> throw new IllegalArgumentException("no adoption oracle for network: " + network);
    };
  }

  /**
   * The oracle for {@code network} using a real-network JDK transport. Convenience for production
   * wiring — the follow/forge telemetry supplies only the network name.
   */
  static ForgeAdoptionOracle forNetwork(String network) {
    return forNetwork(network, jdkTransport(DEFAULT_TIMEOUT));
  }
}
