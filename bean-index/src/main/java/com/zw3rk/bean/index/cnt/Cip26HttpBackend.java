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
package com.zw3rk.bean.index.cnt;

import com.zw3rk.bean.index.anchor.AddressPolicy;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The <b>fallback</b> {@link Cip26TokenRegistrySource.Backend}: fetches {@code
 * <base>/metadata/<subject>} from a {@code tokens.cardano.org}-style CIP-26 metadata server. It
 * reuses {@code AnchorResolver}'s hardening <em>verbatim</em> — the same shape used for fetching
 * attacker-influenced anchor URLs at fleet scale:
 *
 * <ul>
 *   <li><b>scheme allow-list</b> — only {@code http}/{@code https};
 *   <li><b>SSRF guard</b> — every resolved {@link InetAddress} is checked against an {@link
 *       AddressPolicy} (default {@link AddressPolicy#blockPrivate()}) before connecting;
 *   <li><b>no redirects</b> — the client never follows 3xx (a redirect can't bounce the fetch to an
 *       internal IP after the SSRF check);
 *   <li><b>size cap</b> — a body over {@code maxBytes} is rejected, never truncated-and-parsed;
 *   <li><b>request timeout</b> — a stalled response is bounded.
 * </ul>
 *
 * <p>A 404 is a definitive "no registry entry" ({@link Optional#empty()}). An SSRF/scheme refusal,
 * an oversize body, a timeout, or any non-200/404 is an {@link IOException} (the source treats it
 * as transient and does not negatively-cache it).
 */
public final class Cip26HttpBackend implements Cip26TokenRegistrySource.Backend {

  private final HttpClient http;
  private final AddressPolicy policy;
  private final long maxBytes;
  private final Duration requestTimeout;
  private final String base; // normalized to end with '/'

  /** Production defaults: no redirects, block private addresses, 1 MiB cap, 20s timeout. */
  public static Cip26HttpBackend of(String baseUrl) {
    return new Cip26HttpBackend(
        HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(10))
            .build(),
        AddressPolicy.blockPrivate(),
        1L << 20,
        Duration.ofSeconds(20),
        baseUrl);
  }

  public Cip26HttpBackend(
      HttpClient http,
      AddressPolicy policy,
      long maxBytes,
      Duration requestTimeout,
      String baseUrl) {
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
    String b = Objects.requireNonNull(baseUrl, "baseUrl").strip();
    this.base = b.endsWith("/") ? b : b + "/";
  }

  @Override
  public Optional<String> fetchMapping(String subject) throws IOException, InterruptedException {
    Objects.requireNonNull(subject, "subject");
    URI uri = URI.create(base + "metadata/" + subject);

    String scheme = uri.getScheme();
    if (scheme == null || !(scheme.equalsIgnoreCase("https") || scheme.equalsIgnoreCase("http"))) {
      throw new IOException("CIP-26 metadata server: refused scheme " + scheme);
    }
    String host = uri.getHost();
    if (host == null) {
      throw new IOException("CIP-26 metadata server: no host in " + uri);
    }
    InetAddress[] addresses;
    try {
      addresses = InetAddress.getAllByName(host);
    } catch (UnknownHostException e) {
      throw new IOException("CIP-26 metadata server: cannot resolve " + host, e);
    }
    for (InetAddress address : addresses) {
      if (!policy.allows(address)) {
        throw new IOException("CIP-26 metadata server: SSRF-blocked address for " + host); // guard
      }
    }

    HttpRequest request = HttpRequest.newBuilder(uri).timeout(requestTimeout).GET().build();
    CompletableFuture<HttpResponse<byte[]>> exchange =
        http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
    HttpResponse<byte[]> response;
    try {
      response = exchange.get(requestTimeout.toMillis(), TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      exchange.cancel(true);
      throw new IOException("CIP-26 metadata server: request timed out", e);
    } catch (ExecutionException e) {
      throw new IOException("CIP-26 metadata server: fetch failed", e);
    }

    int status = response.statusCode();
    if (status == 404) {
      return Optional.empty(); // definitive: no registry entry
    }
    if (status != 200) {
      throw new IOException("CIP-26 metadata server: HTTP " + status);
    }
    byte[] body = response.body();
    if (body.length > maxBytes) {
      throw new IOException("CIP-26 metadata server: body exceeds " + maxBytes + " bytes");
    }
    return Optional.of(new String(body, StandardCharsets.UTF_8));
  }
}
