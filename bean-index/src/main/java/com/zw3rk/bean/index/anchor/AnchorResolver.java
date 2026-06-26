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
 *       block private/loopback/link-local) before connecting;
 *   <li><b>scheme allow-list</b> — only {@code http}/{@code https} ({@code file://} etc. are
 *       BLOCKED; {@code ipfs://} gateway support is a follow-up);
 *   <li><b>no redirects</b> — the client never follows 3xx (a redirect can't bounce us to an
 *       internal IP after the SSRF check); an unfollowed redirect reads as UNFETCHABLE;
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
   * Resolution result. {@code bytes} is the verified document on {@link Verdict#OK}, else {@code
   * null}. The array is defensively copied in; the accessor returns the internal reference — do not
   * mutate it.
   */
  public record Result(Verdict verdict, byte[] bytes) {
    public Result {
      bytes = bytes == null ? null : bytes.clone();
    }
  }

  private final HttpClient http;
  private final AddressPolicy policy;
  private final long maxBytes;
  private final Duration requestTimeout;

  /** Production defaults: no redirects, 10s connect, block private addresses, 4 MiB cap. */
  public AnchorResolver() {
    this(
        HttpClient.newBuilder()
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

  /** Fetch {@code url}, verify its bytes against {@code expectedHash}, and return the verdict. */
  public Result resolve(String url, byte[] expectedHash) {
    URI uri;
    try {
      uri = URI.create(url);
    } catch (RuntimeException e) {
      return new Result(Verdict.BLOCKED, null);
    }
    String scheme = uri.getScheme();
    if (scheme == null || !(scheme.equalsIgnoreCase("https") || scheme.equalsIgnoreCase("http"))) {
      return new Result(Verdict.BLOCKED, null); // file://, ftp://, ipfs:// (gateway is a follow-up)
    }
    String host = uri.getHost();
    if (host == null) {
      return new Result(Verdict.BLOCKED, null);
    }
    InetAddress[] addresses;
    try {
      addresses = InetAddress.getAllByName(host);
    } catch (UnknownHostException e) {
      return new Result(Verdict.UNFETCHABLE, null);
    }
    if (addresses.length == 0) {
      return new Result(Verdict.UNFETCHABLE, null);
    }
    for (InetAddress address : addresses) {
      if (!policy.allows(address)) {
        return new Result(Verdict.BLOCKED, null); // SSRF guard
      }
    }

    HttpRequest request = HttpRequest.newBuilder(uri).timeout(requestTimeout).GET().build();
    HttpResponse<byte[]> response;
    CompletableFuture<HttpResponse<byte[]>> exchange =
        http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
    try {
      response = exchange.get(requestTimeout.toMillis(), TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      exchange.cancel(true);
      return new Result(Verdict.UNFETCHABLE, null);
    } catch (InterruptedException e) {
      exchange.cancel(true);
      Thread.currentThread().interrupt();
      return new Result(Verdict.UNFETCHABLE, null);
    } catch (ExecutionException e) {
      return new Result(Verdict.UNFETCHABLE, null);
    }
    if (response.statusCode() != 200) {
      return new Result(Verdict.UNFETCHABLE, null); // 3xx (unfollowed) / 4xx / 5xx
    }
    byte[] body = response.body();
    if (body.length > maxBytes) {
      return new Result(Verdict.UNFETCHABLE, null); // oversize — reject, don't verify
    }
    return Arrays.equals(Blake2b.hash256(body), expectedHash)
        ? new Result(Verdict.OK, body)
        : new Result(Verdict.MISMATCH, null);
  }
}
