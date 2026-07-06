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

import com.zw3rk.bean.crypto.Blake2b;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Fetches an off-chain document pinned on-chain by an anchor — a URL plus a Blake2b-256 hash — and
 * <b>fail-closed verifies</b> {@code Blake2b-256(body) == hash} (Workstream E;
 * lode/plan/bean-sentry-enrichment-design.md §E). Generalises {@code PoolMetadataResolver} to any
 * anchor kind (pool / DRep / governance / constitution / vote) and adds the hardening that fetching
 * attacker-controlled URLs at fleet scale demands:
 *
 * <ul>
 *   <li><b>SSRF</b> — every resolved address is checked against an {@link AddressPolicy} (default:
 *       block private/loopback/link-local) before connecting — <b>on every hop</b> (see redirects);
 *   <li><b>scheme allow-list</b> — only {@code http}/{@code https} ({@code file://} etc. are
 *       BLOCKED; {@code ipfs://} gateway support is a follow-up);
 *   <li><b>bounded, SSRF-checked redirects</b> — the underlying {@link HttpClient} must be built
 *       {@code Redirect.NEVER}; this resolver follows 3xx <b>itself</b>, up to {@value
 *       #MAX_REDIRECTS} hops, re-running the scheme + host + {@link AddressPolicy} SSRF check
 *       against each {@code Location} <em>before</em> connecting to it. So a URL-shortener anchor
 *       ({@code tinyurl}/{@code bit.ly}/{@code git.io} → 301/302) resolves to its 200
 *       (task&nbsp;#71), while a redirect that bounces to an internal address is still {@link
 *       Verdict#BLOCKED}; a relative {@code Location} resolves against the prior URL; a loop or an
 *       over-long chain reads as {@link Verdict#UNFETCHABLE}. Delegating redirect-following to a
 *       redirect-following {@code HttpClient} would bypass the per-hop SSRF re-check — hence {@code
 *       Redirect.NEVER} is required;
 *   <li><b>size cap</b> — at most {@code maxBytes} are read; an oversize body is rejected, never
 *       truncated-and-verified.
 * </ul>
 *
 * <p>The verdict is never silently dropped: a {@link Verdict#MISMATCH} (published bytes ≠ the
 * registered hash) and a {@link Verdict#UNFETCHABLE} are themselves intelligence.
 *
 * <p><b>Residual risk:</b> a DNS-rebinding attacker could return a public address for the SSRF
 * check then a private one to the HTTP client; pinning the checked address is a follow-up. The size
 * cap + no-redirects + private-range block cover the common vectors.
 */
public final class AnchorResolver implements AnchorFetcher {

  /** The outcome of resolving one anchor. */
  public enum Verdict {
    /** Fetched and {@code Blake2b-256(body) == hash}. */
    OK,
    /** Fetched but the bytes' hash did not match the on-chain hash. */
    MISMATCH,
    /** Not fetchable (DNS failure, non-200, I/O error, oversize). */
    UNFETCHABLE,
    /** Refused before fetching (bad scheme or an SSRF-blocked address). */
    BLOCKED
  }

  /**
   * The precise sub-cause of a non-OK outcome (ADR-0036). {@link Verdict} collapses the failure
   * space into three buckets ({@code MISMATCH}/{@code UNFETCHABLE}/{@code BLOCKED}); {@code
   * FailReason} preserves what the resolver actually knew at the failure site — DNS failure vs an
   * SSRF block vs a timeout vs a 404 vs a redirect loop — so the merged UNFETCHABLE row becomes a
   * triage surface. Mapped 1:1 to the resolver's return sites; persisted on {@code
   * sentry.metadata_anchor.reason} beneath the unchanged {@code hash_verified} axis.
   */
  public enum FailReason {
    /** OK path — fetched and verified. */
    NONE,
    /** Non-http(s) scheme (file://, ipfs://, …). */
    BAD_SCHEME,
    /** Unparseable URI or a null host. */
    BAD_URL,
    /** DNS resolution failed (unknown host / no addresses). */
    DNS_FAILURE,
    /** An address the SSRF {@link AddressPolicy} rejects (private/loopback/link-local). */
    SSRF_BLOCKED,
    /** The request timed out. */
    TIMEOUT,
    /** An I/O error or interruption during the exchange. */
    IO_ERROR,
    /** A redirect loop or an over-long (&gt;5-hop) chain. */
    TOO_MANY_REDIRECTS,
    /** A 3xx with no {@code Location} header. */
    REDIRECT_NO_LOCATION,
    /** A 3xx whose {@code Location} is not a followable URI. */
    BAD_REDIRECT_LOCATION,
    /** A non-200 4xx/5xx terminal status (carried in {@code httpStatus}). */
    HTTP_ERROR,
    /** The body exceeded {@code maxBytes}. */
    OVERSIZE,
    /** Fetched, but {@code Blake2b-256(body) != hash}. */
    HASH_MISMATCH
  }

  /**
   * Resolution result. {@code bytes} is the verified document on {@link Verdict#OK}, else {@code
   * null}. The array is defensively copied in; the accessor returns the internal reference — do not
   * mutate it. {@code reason} is the precise sub-cause (ADR-0036); {@code httpStatus} is the
   * terminal HTTP status (2xx on OK, the 4xx/5xx on {@code HTTP_ERROR}, else 0); {@code finalUrl}
   * is the last URL reached after any redirects ({@code ""} when unknown).
   */
  public record Result(
      Verdict verdict, byte[] bytes, FailReason reason, int httpStatus, String finalUrl) {
    public Result {
      bytes = bytes == null ? null : bytes.clone();
      reason = reason == null ? FailReason.NONE : reason;
      finalUrl = finalUrl == null ? "" : finalUrl;
    }

    /**
     * Convenience for callers/tests that carry only a verdict + bytes (e.g. a fake fetcher). The
     * reason defaults to the verdict's generic sub-cause; the real {@link #resolve} path always
     * constructs the precise reason/status/URL.
     */
    public Result(Verdict verdict, byte[] bytes) {
      this(verdict, bytes, defaultReason(verdict), 0, "");
    }

    private static FailReason defaultReason(Verdict verdict) {
      return switch (verdict) {
        case OK -> FailReason.NONE;
        case MISMATCH -> FailReason.HASH_MISMATCH;
        case BLOCKED -> FailReason.SSRF_BLOCKED;
        case UNFETCHABLE -> FailReason.IO_ERROR;
      };
    }
  }

  /** Maximum number of 3xx hops followed before bailing (loop / over-long chain ⇒ UNFETCHABLE). */
  static final int MAX_REDIRECTS = 5;

  private final HttpClient http;
  private final AddressPolicy policy;
  private final long maxBytes;
  private final Duration requestTimeout;

  /**
   * Production defaults: manual (SSRF-checked) redirects, 10s connect, block private, 4 MiB cap.
   */
  public AnchorResolver() {
    this(
        HttpClient.newBuilder()
            // MUST be NEVER: this resolver follows redirects itself so it can re-apply the SSRF
            // AddressPolicy to every Location. A redirect-following client would bypass that guard.
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(10))
            .build(),
        AddressPolicy.blockPrivate(),
        4L << 20,
        Duration.ofSeconds(20));
  }

  public AnchorResolver(HttpClient http, AddressPolicy policy, long maxBytes) {
    this(http, policy, maxBytes, Duration.ofSeconds(20));
  }

  /**
   * @param http the HTTP client; it <b>must</b> be built {@code followRedirects(Redirect.NEVER)} —
   *     this resolver follows 3xx manually so it can re-apply {@code policy} to each {@code
   *     Location}, and a redirect-following client would silently bypass that per-hop SSRF check.
   */
  public AnchorResolver(
      HttpClient http, AddressPolicy policy, long maxBytes, Duration requestTimeout) {
    this.http = Objects.requireNonNull(http, "http");
    this.policy = Objects.requireNonNull(policy, "policy");
    if (maxBytes <= 0) {
      throw new IllegalArgumentException("maxBytes must be > 0");
    }
    this.maxBytes = maxBytes;
    this.requestTimeout = Objects.requireNonNull(requestTimeout, "requestTimeout");
    if (requestTimeout.isZero() || requestTimeout.isNegative()) {
      throw new IllegalArgumentException("requestTimeout must be > 0");
    }
  }

  /**
   * Fetch {@code url}, verify its bytes against {@code expectedHash}, and return the verdict.
   * Follows up to {@value #MAX_REDIRECTS} redirects, re-running the SSRF {@link AddressPolicy}
   * check on each {@code Location} before connecting to it (see the class doc).
   */
  public Result resolve(String url, byte[] expectedHash) {
    URI uri;
    try {
      uri = URI.create(url);
    } catch (RuntimeException e) {
      // Unparseable input — we never reached a URL, so final_url is unknown.
      return new Result(Verdict.BLOCKED, null, FailReason.BAD_URL, 0, "");
    }

    int hops = 0;
    while (true) {
      String at =
          uri.toString(); // the URL currently being tried — reported as final_url on failure
      // SSRF/scheme guard — re-applied to EVERY hop, so a redirect can't bounce us to an internal
      // address after the first URL passed. Present ⇒ a terminal verdict (BLOCKED/UNFETCHABLE).
      Optional<Result> blocked = guard(uri);
      if (blocked.isPresent()) {
        return blocked.get();
      }

      Fetch fetch = send(uri);
      if (fetch.response() == null) {
        return new Result(Verdict.UNFETCHABLE, null, fetch.failure(), 0, at); // timeout / I/O
      }
      HttpResponse<byte[]> response = fetch.response();
      int status = response.statusCode();

      if (isRedirect(status)) {
        if (++hops > MAX_REDIRECTS) {
          // loop or over-long chain — bail, don't hang
          return new Result(Verdict.UNFETCHABLE, null, FailReason.TOO_MANY_REDIRECTS, 0, at);
        }
        Optional<String> location = response.headers().firstValue("Location");
        if (location.isEmpty()) {
          // a 3xx with nothing to follow
          return new Result(Verdict.UNFETCHABLE, null, FailReason.REDIRECT_NO_LOCATION, 0, at);
        }
        try {
          uri = uri.resolve(location.get()); // relative Location resolves against the prior URL
        } catch (RuntimeException e) {
          // a malformed Location is not followable
          return new Result(Verdict.BLOCKED, null, FailReason.BAD_REDIRECT_LOCATION, 0, at);
        }
        continue; // loop: the new target is guarded (scheme + SSRF) before the next fetch
      }

      if (status != 200) {
        // 4xx / 5xx / unhandled 3xx — carry the terminal status for triage
        return new Result(Verdict.UNFETCHABLE, null, FailReason.HTTP_ERROR, status, at);
      }
      byte[] body = response.body();
      if (body.length > maxBytes) {
        // oversize — reject, don't verify (we did get a 200)
        return new Result(Verdict.UNFETCHABLE, null, FailReason.OVERSIZE, 200, at);
      }
      return Arrays.equals(Blake2b.hash256(body), expectedHash)
          ? new Result(Verdict.OK, body, FailReason.NONE, 200, at)
          : new Result(Verdict.MISMATCH, null, FailReason.HASH_MISMATCH, 200, at);
    }
  }

  /** The redirect status codes we follow (moved-permanently / found / see-other / temporary). */
  private static boolean isRedirect(int status) {
    return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
  }

  /**
   * The scheme + host + SSRF pre-flight for one URL. Returns a terminal {@link Result} to short out
   * with (BLOCKED for a bad scheme/host or an SSRF-policy-rejected address; UNFETCHABLE for a DNS
   * failure), or {@link Optional#empty()} when the URL is safe to fetch.
   */
  private Optional<Result> guard(URI uri) {
    String at = uri.toString();
    String scheme = uri.getScheme();
    if (scheme == null || !(scheme.equalsIgnoreCase("https") || scheme.equalsIgnoreCase("http"))) {
      // file://, ftp://, ipfs:// (follow-up)
      return Optional.of(new Result(Verdict.BLOCKED, null, FailReason.BAD_SCHEME, 0, at));
    }
    String host = uri.getHost();
    if (host == null) {
      return Optional.of(new Result(Verdict.BLOCKED, null, FailReason.BAD_URL, 0, at));
    }
    InetAddress[] addresses;
    try {
      addresses = InetAddress.getAllByName(host);
    } catch (UnknownHostException e) {
      return Optional.of(new Result(Verdict.UNFETCHABLE, null, FailReason.DNS_FAILURE, 0, at));
    }
    if (addresses.length == 0) {
      return Optional.of(new Result(Verdict.UNFETCHABLE, null, FailReason.DNS_FAILURE, 0, at));
    }
    for (InetAddress address : addresses) {
      if (!policy.allows(address)) {
        // SSRF guard — re-checked per hop
        return Optional.of(new Result(Verdict.BLOCKED, null, FailReason.SSRF_BLOCKED, 0, at));
      }
    }
    return Optional.empty(); // safe to fetch
  }

  /**
   * The outcome of one HTTP exchange: exactly one of {@code response} (2xx-or-otherwise received)
   * or {@code failure} (the sub-cause of a timeout / I/O error) is non-null.
   */
  private record Fetch(HttpResponse<byte[]> response, FailReason failure) {}

  /** Issue the GET for {@code uri}, bounded by {@code requestTimeout}. */
  private Fetch send(URI uri) {
    HttpRequest request = HttpRequest.newBuilder(uri).timeout(requestTimeout).GET().build();
    CompletableFuture<HttpResponse<byte[]>> exchange =
        http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
    try {
      return new Fetch(exchange.get(requestTimeout.toMillis(), TimeUnit.MILLISECONDS), null);
    } catch (TimeoutException e) {
      exchange.cancel(true);
      return new Fetch(null, FailReason.TIMEOUT);
    } catch (InterruptedException e) {
      exchange.cancel(true);
      Thread.currentThread().interrupt();
      return new Fetch(null, FailReason.IO_ERROR);
    } catch (ExecutionException e) {
      return new Fetch(null, FailReason.IO_ERROR);
    }
  }
}
