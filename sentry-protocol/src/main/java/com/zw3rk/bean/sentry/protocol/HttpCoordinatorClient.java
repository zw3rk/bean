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
      HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
      if (resp.statusCode() == 200) {
        return Optional.of(BloomFilter.fromBytes(resp.body()));
      }
      return Optional.empty(); // 304 not-modified, or any error — keep the current bloom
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
      HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
      if (resp.statusCode() != 200) {
        throw new IllegalStateException("claim: HTTP " + resp.statusCode());
      }
      return ClaimCodec.decodeResponse(resp.body());
    } catch (IOException | InterruptedException e) {
      if (e instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      throw new IllegalStateException("claim failed", e);
    }
  }

  @Override
  public void putBody(String presignedUrl, byte[] body) {
    try {
      HttpRequest req =
          HttpRequest.newBuilder(URI.create(presignedUrl))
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
}
