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
package com.zw3rk.bean.node.mithril;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;

/**
 * Outbound-fetch policy for the in-node Mithril bootstrap (BOOT-01). The aggregator hands bean an
 * archive-location URI drawn from <b>untrusted</b> metadata; before bean dials it, this policy
 * rejects anything that could turn the boot path into a server-side request forgery (SSRF)
 * primitive or a plaintext downgrade:
 *
 * <ul>
 *   <li><b>HTTPS only.</b> A {@code http://} (or any non-{@code https}) URI is rejected — the
 *       certificate chain is verified fail-closed later, but the transport itself must be TLS.
 *   <li><b>No internal targets.</b> Every address the host resolves to must be a public, routable
 *       unicast address; loopback, any-local, link-local (incl. the {@code 169.254.169.254} cloud
 *       metadata endpoint), private/site-local, unique-local IPv6 and multicast addresses are
 *       rejected. Resolution is checked so a public-looking host that DNS-rebinds to an internal
 *       address is still refused.
 * </ul>
 *
 * <p>Pure and side-effect-free apart from the DNS lookup (injectable via {@link HostResolver} for
 * hermetic tests). Callers apply it to <i>every</i> outbound URL — including each redirect hop.
 */
public final class MithrilFetchPolicy {

  private MithrilFetchPolicy() {}

  /** Resolves a host to its addresses — the DNS seam, so tests can drive the SSRF checks. */
  @FunctionalInterface
  public interface HostResolver {
    InetAddress[] resolve(String host) throws UnknownHostException;
  }

  private static final HostResolver SYSTEM_RESOLVER = InetAddress::getAllByName;

  /** Validate {@code uri} against the policy using the system DNS resolver. */
  public static void checkUri(URI uri) throws IOException {
    checkUri(uri, SYSTEM_RESOLVER);
  }

  /**
   * Validate {@code uri} against the policy, resolving its host with {@code resolver}. Throws
   * {@link IOException} on any violation; returns normally if the URI is safe to fetch.
   */
  public static void checkUri(URI uri, HostResolver resolver) throws IOException {
    validate(uri, resolver);
  }

  /**
   * A fetch URI validated against the policy, carrying the exact addresses it was checked at
   * (CON-19). Callers must dial one of {@link #addresses} literally — re-resolving the host at
   * connect time re-opens the DNS-rebinding TOCTOU this record closes (the checker's public
   * address, the connector's internal one).
   *
   * @param uri the original (https) URI, for path/query and redirect resolution
   * @param host the original hostname, for SNI, the Host header and hostname verification
   * @param port the effective port (the URI port, or 443)
   * @param addresses the validated resolved addresses, in resolver order
   */
  public record ValidatedFetch(
      URI uri, String host, int port, java.util.List<InetAddress> addresses) {
    public ValidatedFetch {
      if (addresses == null || addresses.isEmpty()) {
        throw new IllegalArgumentException("a validated fetch carries at least one address");
      }
    }
  }

  /**
   * Validate {@code uri} against the policy, resolving its host once with {@code resolver}, and
   * return the checked addresses for a pinned dial. Throws {@link IOException} on any violation.
   */
  public static ValidatedFetch validate(URI uri, HostResolver resolver) throws IOException {
    if (uri == null) {
      throw new IOException("refusing to fetch a null URI");
    }
    String scheme = uri.getScheme();
    if (scheme == null || !scheme.equalsIgnoreCase("https")) {
      throw new IOException("refusing non-HTTPS Mithril fetch URI: " + uri);
    }
    String host = uri.getHost();
    if (host == null || host.isBlank()) {
      throw new IOException("refusing Mithril fetch URI without a host: " + uri);
    }
    InetAddress[] addresses;
    try {
      addresses = resolver.resolve(host);
    } catch (UnknownHostException e) {
      throw new IOException("cannot resolve Mithril fetch host '" + host + "'", e);
    }
    if (addresses == null || addresses.length == 0) {
      throw new IOException("Mithril fetch host '" + host + "' resolved to no address");
    }
    for (InetAddress addr : addresses) {
      if (!isPublicUnicast(addr)) {
        throw new IOException(
            "refusing Mithril fetch to a non-public address ("
                + addr.getHostAddress()
                + " for host '"
                + host
                + "') — possible SSRF");
      }
    }
    int port = uri.getPort() == -1 ? 443 : uri.getPort();
    return new ValidatedFetch(uri, host, port, java.util.List.of(addresses));
  }

  /** The system DNS resolver, for production callers that validate-then-dial in one step. */
  static HostResolver systemResolver() {
    return SYSTEM_RESOLVER;
  }

  /**
   * True only for a globally-routable unicast address. Rejects loopback, any-local, link-local,
   * site-local (RFC-1918 / deprecated fec0::/10), IPv6 unique-local (fc00::/7) and multicast.
   */
  static boolean isPublicUnicast(InetAddress addr) {
    if (addr.isLoopbackAddress()
        || addr.isAnyLocalAddress()
        || addr.isLinkLocalAddress()
        || addr.isSiteLocalAddress()
        || addr.isMulticastAddress()) {
      return false;
    }
    // IPv6 unique-local addresses (fc00::/7) are not covered by isSiteLocalAddress in the JDK.
    byte[] bytes = addr.getAddress();
    if (bytes.length == 16 && (bytes[0] & 0xFE) == 0xFC) {
      return false;
    }
    return true;
  }
}
