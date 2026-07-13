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
package com.zw3rk.bean.sentry.protocol;

import com.zw3rk.bean.sentry.event.BloomFilter;
import com.zw3rk.bean.sentry.event.ClaimCodec;
import com.zw3rk.bean.sentry.event.ClaimRequest;
import com.zw3rk.bean.sentry.event.ClaimResponse;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;

/**
 * The {@link CoordinatorClient} over HTTP — the same wire whether a Cloudflare Worker (C2) or the
 * JDK module (C3) is on the other end (lode/plan/bean-sentry-coordinator.md §1). Bloom + claim use
 * the bean wire formats ({@link BloomFilter} binary, {@link ClaimCodec} CBOR); {@code putBody} is a
 * plain PUT to the presigned R2 URL. JDK {@link HttpClient} only — no dependency.
 *
 * <p>Failure policy matches the capture loop's best-effort contract: a bloom fetch that errors
 * returns empty (keep the current bloom), but a failed claim throws — {@link
 * BodyCaptureCoordinator} catches that and drops the batch (the body re-offers on a later
 * sighting).
 */
public final class HttpCoordinatorClient implements CoordinatorClient {

  /**
   * SENTRY-10: cap the bloom response so a hostile/compromised coordinator cannot make us buffer an
   * arbitrarily large body (nor let {@code BloomFilter.fromBytes} allocate from a wire-supplied
   * {@code m}). Generous headroom over the ~128 KiB production bloom (1 Mi bits); tied to the
   * coordinator's bloom geometry — raise both together if the fleet ever grows the bloom.
   */
  public static final int MAX_BLOOM_RESPONSE_BYTES = 1 << 20; // 1 MiB

  /** SENTRY-10: the claim response is small CBOR — cap it far tighter than the bloom. */
  public static final int MAX_CLAIM_RESPONSE_BYTES = 64 << 10; // 64 KiB

  private final HttpClient http;
  private final String baseUrl;
  private final String authToken;
  private final Duration requestTimeout = Duration.ofSeconds(15);

  public HttpCoordinatorClient(String baseUrl, String authToken) {
    this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    this.authToken = authToken == null ? "" : authToken;
  }

  @Override
  public Optional<BloomFilter> fetchBloom(String network, long haveGeneration) {
    try {
      HttpRequest req =
          auth(HttpRequest.newBuilder(
                  URI.create(
                      baseUrl
                          + "/v1/known.bloom?network="
                          + URLEncoder.encode(network, StandardCharsets.UTF_8)
                          + "&have="
                          + haveGeneration)))
              .timeout(requestTimeout)
              .GET()
              .build();
      HttpResponse<InputStream> resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
      try (InputStream in = resp.body()) {
        if (resp.statusCode() != 200) {
          return Optional.empty(); // 304 not-modified, or any error — keep the current bloom
        }
        return Optional.of(BloomFilter.fromBytes(readBounded(in, MAX_BLOOM_RESPONSE_BYTES)));
      }
    } catch (IOException | InterruptedException | RuntimeException e) {
      if (e instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      return Optional.empty();
    }
  }

  @Override
  public ClaimResponse claim(ClaimRequest request) {
    try {
      HttpRequest req =
          auth(HttpRequest.newBuilder(URI.create(baseUrl + "/v1/bodies/claim")))
              .timeout(requestTimeout)
              .header("Content-Type", "application/cbor")
              .POST(HttpRequest.BodyPublishers.ofByteArray(ClaimCodec.encodeRequest(request)))
              .build();
      HttpResponse<InputStream> resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
      try (InputStream in = resp.body()) {
        if (resp.statusCode() != 200) {
          throw new IllegalStateException("claim: HTTP " + resp.statusCode());
        }
        return ClaimCodec.decodeResponse(readBounded(in, MAX_CLAIM_RESPONSE_BYTES));
      }
    } catch (IOException | InterruptedException e) {
      if (e instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      throw new IllegalStateException("claim failed", e);
    }
  }

  @Override
  public void putBody(String presignedUrl, byte[] body) {
    URI target = URI.create(presignedUrl);
    requireAllowedOrigin(target); // SENTRY-10: constrain the coordinator-supplied PUT target
    try {
      HttpRequest req =
          HttpRequest.newBuilder(target)
              .timeout(requestTimeout)
              .header("Content-Type", "application/octet-stream")
              .PUT(HttpRequest.BodyPublishers.ofByteArray(body))
              .build();
      HttpResponse<Void> resp = http.send(req, HttpResponse.BodyHandlers.discarding());
      if (resp.statusCode() / 100 != 2) {
        throw new IllegalStateException("putBody: HTTP " + resp.statusCode());
      }
    } catch (IOException | InterruptedException e) {
      if (e instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      throw new IllegalStateException("putBody failed", e);
    }
  }

  private HttpRequest.Builder auth(HttpRequest.Builder b) {
    return authToken.isEmpty() ? b : b.header("Authorization", "Bearer " + authToken);
  }

  /**
   * Read at most {@code max} bytes, throwing if the stream carries more (SENTRY-10). {@code
   * readNBytes(max + 1)} never allocates more than {@code max + 1} bytes, so an over-limit response
   * is a bounded transient — never buffered whole. A truncation-throw is caught upstream (bloom →
   * keep current; claim → drop the batch, re-offer later).
   */
  private static byte[] readBounded(InputStream in, int max) throws IOException {
    byte[] bytes = in.readNBytes(max + 1);
    if (bytes.length > max) {
      throw new IllegalStateException("coordinator response exceeds " + max + " bytes");
    }
    return bytes;
  }

  /**
   * Constrain the coordinator-supplied presigned PUT URL (SENTRY-10). R2/S3 presigned URLs are
   * always https, so https is the normal accept; http is permitted <em>only</em> to a loopback host
   * (the local test/dev stub). Everything else — http to an external or internal host (a {@code
   * 10.x} service, the {@code 169.254.169.254} metadata endpoint), or any non-network scheme — is
   * refused, bounding the blast radius (SSRF, exfiltration pivot) of a compromised/buggy coordinator.
   * We do not pin the exact R2 host — the coordinator legitimately rotates buckets/accounts.
   */
  private static void requireAllowedOrigin(URI url) {
    String scheme = url.getScheme();
    String host = url.getHost();
    if (host == null || host.isBlank()) {
      throw new IllegalArgumentException("putBody: presigned URL has no host: " + url);
    }
    if ("https".equalsIgnoreCase(scheme) || ("http".equalsIgnoreCase(scheme) && isLoopback(host))) {
      return;
    }
    throw new IllegalArgumentException(
        "putBody: refusing presigned URL scheme="
            + scheme
            + " host="
            + host
            + " — only https (or http to loopback) is allowed");
  }

  /**
   * A string-only loopback check — never resolve an attacker-supplied hostname (no DNS, no rebinding
   * TOCTOU). Just the standard loopback literals; any other host over http is refused.
   */
  private static boolean isLoopback(String host) {
    return host.equals("localhost")
        || host.equals("::1")
        || host.equals("[::1]")
        || host.startsWith("127.");
  }
}
