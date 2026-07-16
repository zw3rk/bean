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
package com.zw3rk.bean.commons.http;

import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/**
 * A reusable, SSRF-resistant outbound-HTTP policy for fetching <b>untrusted</b> artifacts (Mithril
 * archives/certificates, coordinator/anchor bodies). It generalises the ad-hoc {@code
 * java.net.http.HttpClient} use in the Mithril aggregator client (remediation finding C6 /
 * BOOT-01), centralising the guards a hand-rolled fetch keeps forgetting:
 *
 * <ul>
 *   <li><b>HTTPS-only.</b> A plaintext {@code http} (or any non-{@code https}) URI is rejected.
 *   <li><b>Host allow-list.</b> The URI host must be an explicitly permitted name.
 *   <li><b>Resolved-address blocking.</b> Every address the host resolves to is checked; a request
 *       is rejected if <em>any</em> address is loopback, any-local ({@code 0.0.0.0} / {@code ::}),
 *       link-local (incl. the {@code 169.254.169.254} cloud-metadata endpoint), site-local (RFC-1918
 *       private ranges), an IPv6 unique-local address ({@code fc00::/7}) or multicast. Blocking on
 *       <em>any</em> resolved address defeats the DNS-rebinding / mixed-answer SSRF trick.
 *   <li><b>Redirect-hop re-validation.</b> Redirects are followed manually so <em>each</em> hop is
 *       re-validated against the full policy (the JDK client would follow a 3xx to a private address
 *       without re-checking).
 *   <li><b>Bounded response bodies.</b> The body subscriber aborts the moment the byte count would
 *       exceed the cap — no unbounded {@code ofByteArray()} buffering of a hostile response.
 *   <li><b>Deadlines.</b> A connect timeout on the client and a per-request timeout.
 * </ul>
 *
 * <p>The DNS resolver is an injectable seam ({@link HostResolver}) so the address-policy tests are
 * hermetic (no live DNS). Nothing fetched here is trusted: bean re-verifies content fail-closed;
 * this class only stops a hostile URL/redirect/oversize-body from being <em>reached</em> or buffered.
 */
public final class BoundedHttp {

  /** A clean, distinct failure for any policy breach (host, scheme, address, redirect, size). */
  public static final class BoundedHttpException extends IOException {
    public BoundedHttpException(String message) {
      super(message);
    }
  }

  /**
   * Resolves a hostname to its addresses. Injectable so the SSRF address checks are testable without
   * live DNS. The default delegates to the platform resolver.
   */
  @FunctionalInterface
  public interface HostResolver {
    InetAddress[] resolve(String host) throws UnknownHostException;

    /** The platform resolver ({@link InetAddress#getAllByName(String)}). */
    static HostResolver system() {
      return InetAddress::getAllByName;
    }
  }

  /**
   * The outbound-fetch policy. {@code allowedHosts} are matched case-insensitively and exactly (no
   * wildcards); an empty set rejects every host. All durations must be positive; {@code
   * maxBodyBytes} must be positive and below {@link Integer#MAX_VALUE} (the assembled body is a
   * {@code byte[]}); {@code maxRedirects} must be non-negative.
   */
  public record Policy(
      Set<String> allowedHosts,
      long maxBodyBytes,
      Duration connectTimeout,
      Duration requestTimeout,
      int maxRedirects) {

    public Policy {
      Objects.requireNonNull(allowedHosts, "allowedHosts");
      // Defensive copy, lower-cased for case-insensitive exact matching.
      List<String> lowered = new ArrayList<>(allowedHosts.size());
      for (String h : allowedHosts) {
        lowered.add(Objects.requireNonNull(h, "host").toLowerCase(Locale.ROOT));
      }
      allowedHosts = Set.copyOf(lowered);
      if (maxBodyBytes <= 0 || maxBodyBytes >= Integer.MAX_VALUE) {
        throw new IllegalArgumentException("maxBodyBytes out of range: " + maxBodyBytes);
      }
      requirePositive(connectTimeout, "connectTimeout");
      requirePositive(requestTimeout, "requestTimeout");
      if (maxRedirects < 0) {
        throw new IllegalArgumentException("maxRedirects must be >= 0: " + maxRedirects);
      }
    }

    private static void requirePositive(Duration d, String name) {
      if (d == null || d.isZero() || d.isNegative()) {
        throw new IllegalArgumentException(name + " must be positive: " + d);
      }
    }

    /** True if {@code host} (case-insensitively) is on the allow-list. */
    public boolean allowsHost(String host) {
      return host != null && allowedHosts.contains(host.toLowerCase(Locale.ROOT));
    }
  }

  private final Policy policy;
  private final HostResolver resolver;
  private final HttpClient client;

  /** A {@code BoundedHttp} using the platform DNS resolver. */
  public BoundedHttp(Policy policy) {
    this(policy, HostResolver.system());
  }

  /** A {@code BoundedHttp} with an injected resolver (for hermetic address-policy tests). */
  public BoundedHttp(Policy policy, HostResolver resolver) {
    this.policy = Objects.requireNonNull(policy, "policy");
    this.resolver = Objects.requireNonNull(resolver, "resolver");
    this.client =
        HttpClient.newBuilder()
            // Follow redirects manually so every hop is re-validated (NEVER, not NORMAL).
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(policy.connectTimeout())
            .build();
  }

  // --- SSRF guards (hermetic) -------------------------------------------------------------------

  /**
   * Validate a request endpoint against the full policy: HTTPS scheme, allow-listed host, and every
   * resolved address non-blocked. Throws {@link BoundedHttpException} on the first violation.
   */
  public void validateEndpoint(URI uri) throws BoundedHttpException {
    Objects.requireNonNull(uri, "uri");
    String scheme = uri.getScheme();
    if (scheme == null || !scheme.equalsIgnoreCase("https")) {
      throw new BoundedHttpException("non-https scheme rejected: " + uri);
    }
    String host = uri.getHost();
    if (host == null || host.isBlank()) {
      throw new BoundedHttpException("uri has no host: " + uri);
    }
    if (!policy.allowsHost(host)) {
      throw new BoundedHttpException("host not allow-listed: " + host);
    }
    InetAddress[] addrs;
    try {
      addrs = resolver.resolve(host);
    } catch (UnknownHostException e) {
      throw new BoundedHttpException("host does not resolve: " + host);
    }
    if (addrs == null || addrs.length == 0) {
      throw new BoundedHttpException("host resolved to no addresses: " + host);
    }
    for (InetAddress a : addrs) {
      if (isBlockedAddress(a)) {
        throw new BoundedHttpException(
            "host " + host + " resolves to a blocked address: " + a.getHostAddress());
      }
    }
  }

  /**
   * Resolve a redirect {@code Location} against the current URI and re-validate it against the full
   * policy. Returns the validated absolute target.
   */
  public URI validateRedirect(URI from, String location) throws BoundedHttpException {
    if (location == null || location.isBlank()) {
      throw new BoundedHttpException("redirect without a Location header from " + from);
    }
    URI target;
    try {
      target = from.resolve(location);
    } catch (IllegalArgumentException e) {
      throw new BoundedHttpException("redirect Location is not a valid URI: " + location);
    }
    validateEndpoint(target);
    return target;
  }

  /**
   * True if {@code a} is an address a fetch of untrusted-but-public content must never reach:
   * loopback, any-local, link-local (incl. {@code 169.254.169.254}), site-local (RFC-1918), an IPv6
   * unique-local address ({@code fc00::/7}), or multicast.
   */
  public static boolean isBlockedAddress(InetAddress a) {
    Objects.requireNonNull(a, "address");
    return a.isLoopbackAddress()
        || a.isAnyLocalAddress()
        || a.isLinkLocalAddress()
        || a.isSiteLocalAddress()
        || a.isMulticastAddress()
        || isUniqueLocalIpv6(a);
  }

  /** IPv6 unique-local addresses {@code fc00::/7} (top 7 bits {@code 1111110}), which the JDK's
   *  {@code isSiteLocalAddress()} does not report. */
  private static boolean isUniqueLocalIpv6(InetAddress a) {
    if (a instanceof Inet6Address) {
      byte[] b = a.getAddress();
      return b.length == 16 && (b[0] & 0xFE) == 0xFC;
    }
    return false;
  }

  // --- Bounded body handler (hermetic) ----------------------------------------------------------

  /** A body handler that aborts once the response would exceed {@link Policy#maxBodyBytes()}. */
  public HttpResponse.BodyHandler<byte[]> boundedBodyHandler() {
    long cap = policy.maxBodyBytes();
    return responseInfo -> new BoundedBodySubscriber(cap);
  }

  /**
   * Accumulates a response body up to a hard byte cap, cancelling the subscription and failing the
   * body future the instant an incoming chunk would push the total over the cap. Package-private so
   * it can be driven directly in tests (no live server required).
   */
  static final class BoundedBodySubscriber implements HttpResponse.BodySubscriber<byte[]> {
    private final long maxBytes;
    private final CompletableFuture<byte[]> body = new CompletableFuture<>();
    private final List<byte[]> chunks = new ArrayList<>();
    private long received;
    private Flow.Subscription subscription;
    private boolean terminated;

    BoundedBodySubscriber(long maxBytes) {
      this.maxBytes = maxBytes;
    }

    @Override
    public CompletionStage<byte[]> getBody() {
      return body;
    }

    @Override
    public void onSubscribe(Flow.Subscription s) {
      this.subscription = s;
      s.request(Long.MAX_VALUE);
    }

    @Override
    public void onNext(List<ByteBuffer> items) {
      if (terminated) {
        return;
      }
      long incoming = 0;
      for (ByteBuffer b : items) {
        incoming += b.remaining();
      }
      if (received + incoming > maxBytes) {
        terminated = true;
        subscription.cancel();
        body.completeExceptionally(
            new BoundedHttpException("response body exceeds " + maxBytes + " bytes"));
        return;
      }
      received += incoming;
      for (ByteBuffer b : items) {
        byte[] copy = new byte[b.remaining()];
        b.get(copy);
        chunks.add(copy);
      }
    }

    @Override
    public void onError(Throwable throwable) {
      if (!terminated) {
        terminated = true;
        body.completeExceptionally(throwable);
      }
    }

    @Override
    public void onComplete() {
      if (terminated) {
        return;
      }
      terminated = true;
      byte[] out = new byte[(int) received];
      int pos = 0;
      for (byte[] c : chunks) {
        System.arraycopy(c, 0, out, pos, c.length);
        pos += c.length;
      }
      body.complete(out);
    }
  }

  // --- Full fetch (integration entry point) -----------------------------------------------------

  /**
   * GET {@code uri} under the full policy: validate the endpoint, dial with a per-request deadline,
   * follow up to {@link Policy#maxRedirects()} redirects (each re-validated), and return the bounded
   * body. Any policy breach throws {@link BoundedHttpException}; a non-2xx terminal response throws
   * {@link IOException}.
   *
   * <p>This is the networked entry point; the SSRF/size guards it composes are unit-tested through
   * {@link #validateEndpoint}, {@link #validateRedirect} and {@link BoundedBodySubscriber} directly.
   */
  public byte[] get(URI uri) throws IOException, InterruptedException {
    URI current = uri;
    int hops = 0;
    while (true) {
      validateEndpoint(current);
      HttpRequest request =
          HttpRequest.newBuilder(current).GET().timeout(policy.requestTimeout()).build();
      HttpResponse<byte[]> response = client.send(request, boundedBodyHandler());
      int status = response.statusCode();
      if (status >= 300 && status < 400) {
        if (++hops > policy.maxRedirects()) {
          throw new BoundedHttpException("too many redirects (> " + policy.maxRedirects() + ")");
        }
        String location = response.headers().firstValue("location").orElse(null);
        current = validateRedirect(current, location);
        continue;
      }
      if (status != 200) {
        throw new IOException("GET " + current + " -> HTTP " + status);
      }
      return response.body();
    }
  }
}
