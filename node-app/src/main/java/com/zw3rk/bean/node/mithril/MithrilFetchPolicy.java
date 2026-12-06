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
   * site-local (RFC-1918 / deprecated fec0::/10), IPv6 unique-local (fc00::/7), multicast, CGNAT
   * (100.64.0.0/10) and the other special-use IPv4/IPv6 ranges below (a resolved aggregator address
   * in any of them is not the public aggregator — possible SSRF/DNS-rebinding).
   */
  static boolean isPublicUnicast(InetAddress addr) {
    if (addr.isLoopbackAddress()
        || addr.isAnyLocalAddress()
        || addr.isLinkLocalAddress()
        || addr.isSiteLocalAddress()
        || addr.isMulticastAddress()) {
      return false;
    }
    byte[] bytes = addr.getAddress();
    if (bytes.length == 4) {
      return isPublicIpv4(bytes[0] & 0xFF, bytes[1] & 0xFF, bytes[2] & 0xFF);
    }
    // IPv6 unique-local addresses (fc00::/7) are not covered by isSiteLocalAddress in the JDK.
    if (bytes.length == 16) {
      // AD64: an IPv4-mapped (::ffff:a.b.c.d) or IPv4-compatible (::a.b.c.d, ::/96) address is
      // judged by its embedded IPv4 — the JDK predicates above test only the 16-byte form, so a
      // raw Inet6Address holding ::ffff:127.0.0.1 would otherwise pass. This also refuses :: and
      // ::1 (embedded 0.0.0.0 / 0.0.0.1, inside 0.0.0.0/8).
      boolean zeroPrefix10 = true;
      for (int i = 0; i < 10; i++) {
        zeroPrefix10 &= bytes[i] == 0;
      }
      if (zeroPrefix10
          && ((bytes[10] == (byte) 0xFF && bytes[11] == (byte) 0xFF)
              || (bytes[10] == 0 && bytes[11] == 0))) {
        return isPublicIpv4(bytes[12] & 0xFF, bytes[13] & 0xFF, bytes[14] & 0xFF);
      }
      if ((bytes[0] & 0xFE) == 0xFC) {
        return false;
      }
      // SEC-F-4: documentation (2001:db8::/32) and NAT64 (64:ff9b::/96, 64:ff9b:1::/48) ranges.
      if (bytes[0] == 0x20 && bytes[1] == 0x01 && bytes[2] == 0x0D && bytes[3] == (byte) 0xB8) {
        return false;
      }
      boolean nat64WellKnown =
          bytes[0] == 0x00
              && bytes[1] == 0x64
              && bytes[2] == (byte) 0xFF
              && bytes[3] == (byte) 0x9B
              && bytes[4] == 0x00
              && bytes[5] == 0x00
              && bytes[6] == 0x00
              && bytes[7] == 0x00
              && bytes[8] == 0x00
              && bytes[9] == 0x00
              && bytes[10] == 0x00
              && bytes[11] == 0x00;
      boolean nat64LocalUse =
          bytes[0] == 0x00
              && bytes[1] == 0x64
              && bytes[2] == (byte) 0xFF
              && bytes[3] == (byte) 0x9B
              && bytes[4] == 0x00
              && bytes[5] == 0x01;
      if (nat64WellKnown || nat64LocalUse) {
        return false;
      }
      return true;
    }
    return true;
  }

  /**
   * SEC-F-4: whether an IPv4 address (first three octets) is outside the special-use ranges —
   * 0.0.0.0/8, 100.64.0.0/10 (CGNAT), 192.0.0.0/24, 192.0.2.0/24 (TEST-NET-1), 198.18.0.0/15
   * (benchmarking), 198.51.100.0/24 (TEST-NET-2), 203.0.113.0/24 (TEST-NET-3), 240.0.0.0/4
   * (reserved). Loopback, private, link-local and multicast IPv4 are refused by the caller's JDK
   * predicates for a real {@code Inet4Address}; for an address embedded in IPv6 they are refused
   * here too.
   */
  private static boolean isPublicIpv4(int b0, int b1, int b2) {
    return b0 != 0
        && b0 != 127
        && b0 != 10
        && (b0 != 172 || (b1 & 0xF0) != 16)
        && (b0 != 192 || b1 != 168)
        && (b0 != 169 || b1 != 254)
        && (b0 & 0xF0) != 0xE0
        && (b0 != 100 || (b1 & 0xC0) != 64)
        && (b0 != 192 || b1 != 0 || b2 != 0)
        && (b0 != 192 || b1 != 0 || b2 != 2)
        && (b0 != 198 || (b1 & 0xFE) != 18)
        && (b0 != 198 || b1 != 51 || b2 != 100)
        && (b0 != 203 || b1 != 0 || b2 != 113)
        && (b0 & 0xF0) != 0xF0;
  }
}
