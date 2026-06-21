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

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * A zero-dependency, offline {@link GeoResolver} over a bundled classpath CSV of {@code
 * CIDR,ASN,ORG,CC} rows (Workstream B; lode/plan/bean-sentry-enrichment-design.md §B). A lookup
 * picks the <b>longest matching prefix</b> (most specific CIDR wins) — the standard IP-to-ASN
 * resolution. IPv4 is sufficient for the buildable core; IPv6 / private hosts resolve through the
 * private-range guard.
 *
 * <p>The bundled dataset ({@code /geoip/asn-country.csv}) is a <b>small, non-authoritative
 * SAMPLE</b> of well-known public ranges — for buildability and tests only. Production accuracy is
 * the infra-gated MaxMind {@code GeoLite2-ASN}/{@code GeoLite2-Country} {@code .mmdb} path: a
 * {@code MaxMindGeoResolver} behind {@link GeoResolver}, with the {@code .mmdb} mounted at deploy
 * (with attribution). That resolver is deliberately <em>not</em> built here.
 *
 * <p>Privacy: this resolver only ever yields a coarse {@link GeoResolver.GeoData} (ASN + org +
 * 2-letter country). The raw host it is handed never leaves the process.
 */
public final class BundledGeoResolver implements GeoResolver {

  /** The bundled sample dataset on the classpath. */
  private static final String RESOURCE = "/geoip/asn-country.csv";

  /** One parsed CSV row: an IPv4 prefix (network ⟂ prefix-length) and its labels. */
  private record Entry(int network, int prefixLen, int mask, long asn, String org, String cc) {}

  // Sorted-ish list of IPv4 prefixes; lookup scans for the longest match. The sample set is tiny
  // (a few dozen rows), so a linear scan is plenty; the production mmdb path uses its own index.
  private final List<Entry> v4Entries;

  private BundledGeoResolver(List<Entry> v4Entries) {
    this.v4Entries = List.copyOf(v4Entries);
  }

  /** Load the bundled sample CSV from the classpath. */
  public static BundledGeoResolver load() {
    try (InputStream in = BundledGeoResolver.class.getResourceAsStream(RESOURCE)) {
      if (in == null) {
        throw new IllegalStateException("bundled geo dataset not found on classpath: " + RESOURCE);
      }
      return loadFrom(in);
    } catch (IOException e) {
      throw new UncheckedIOException("loading bundled geo dataset " + RESOURCE, e);
    }
  }

  /** Parse a {@code CIDR,ASN,ORG,CC} CSV stream (package-visible for tests with custom data). */
  static BundledGeoResolver loadFrom(InputStream in) throws IOException {
    List<Entry> entries = new ArrayList<>();
    try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
      String line;
      while ((line = r.readLine()) != null) {
        line = line.trim();
        if (line.isEmpty() || line.startsWith("#")) {
          continue; // blank or comment (the sample header)
        }
        Entry e = parseRow(line);
        if (e != null) {
          entries.add(e);
        }
      }
    }
    return new BundledGeoResolver(entries);
  }

  private static Entry parseRow(String line) {
    // CIDR,ASN,ORG,CC — ORG may itself contain no commas in the sample; split into exactly 4.
    String[] f = line.split(",", 4);
    if (f.length < 4) {
      return null; // malformed row — skip (a label dataset is best-effort, never a gate)
    }
    String cidr = f[0].trim();
    int slash = cidr.indexOf('/');
    if (slash < 0) {
      return null;
    }
    String addr = cidr.substring(0, slash);
    int prefixLen;
    long asn;
    try {
      prefixLen = Integer.parseInt(cidr.substring(slash + 1).trim());
      asn = Long.parseLong(f[1].trim());
    } catch (NumberFormatException badNumber) {
      return null;
    }
    if (prefixLen < 0 || prefixLen > 32) {
      return null; // IPv4 only in the bundled core
    }
    int ip = parseIpv4(addr);
    if (ip == Integer.MIN_VALUE && !"0.0.0.0".equals(addr)) {
      return null; // unparseable (e.g. an IPv6 row) — skip in the IPv4 sample
    }
    int mask = maskFor(prefixLen);
    return new Entry(ip & mask, prefixLen, mask, asn, f[2].trim(), f[3].trim());
  }

  @Override
  public GeoData resolve(String hostOrIp) {
    if (hostOrIp == null || hostOrIp.isEmpty()) {
      return GeoData.UNKNOWN;
    }
    InetAddress addr;
    try {
      // A literal IP parses with no DNS; a hostname would resolve here — but the sentry already
      // holds the connecting IP from the socket, so callers pass an IP. getByName on a literal does
      // not hit the network.
      addr = InetAddress.getByName(hostOrIp);
    } catch (UnknownHostException unresolvable) {
      return GeoData.UNKNOWN;
    }
    if (isPrivateOrReserved(addr)) {
      return GeoData.PRIVATE; // (0, "", "ZZ") — no public attribution for private/reserved space
    }
    byte[] raw = addr.getAddress();
    if (raw.length != 4) {
      return GeoData.UNKNOWN; // IPv6 public lookup is the mmdb path; the sample is IPv4-only
    }
    int ip =
        ((raw[0] & 0xFF) << 24)
            | ((raw[1] & 0xFF) << 16)
            | ((raw[2] & 0xFF) << 8)
            | (raw[3] & 0xFF);
    return lookupV4(ip);
  }

  /** Longest-prefix match over the IPv4 entries (most specific CIDR wins). */
  private GeoData lookupV4(int ip) {
    Entry best = null;
    for (Entry e : v4Entries) {
      if ((ip & e.mask()) == e.network() && (best == null || e.prefixLen() > best.prefixLen())) {
        best = e;
      }
    }
    return best == null ? GeoData.UNKNOWN : new GeoData(best.asn(), best.org(), best.cc());
  }

  // ── address classification ──────────────────────────────────────────────────────────────────

  /**
   * True for the non-routable / special-use ranges the design enumerates: 10/8, 172.16/12,
   * 192.168/16, 127/8 (loopback), 169.254/16 (link-local), plus IPv6 ::1, fe80::/10 (link-local),
   * and fc00::/7 (unique-local). These carry no public ASN/country, so they resolve to {@code ZZ}.
   */
  private static boolean isPrivateOrReserved(InetAddress addr) {
    // JDK covers loopback, link-local, and IPv4 site-local (10/8, 172.16/12, 192.168/16) +
    // multicast directly. We additionally flag IPv6 unique-local (fc00::/7), which the JDK does
    // not.
    if (addr.isLoopbackAddress()
        || addr.isLinkLocalAddress()
        || addr.isSiteLocalAddress()
        || addr.isAnyLocalAddress()
        || addr.isMulticastAddress()) {
      return true;
    }
    byte[] raw = addr.getAddress();
    if (raw.length == 16) {
      return (raw[0] & 0xFE) == 0xFC; // fc00::/7 unique-local
    }
    return false;
  }

  // ── IPv4 parsing helpers ────────────────────────────────────────────────────────────────────

  /** Parse dotted-quad IPv4 to a big-endian int; {@link Integer#MIN_VALUE} on failure. */
  private static int parseIpv4(String s) {
    String[] octets = s.split("\\.");
    if (octets.length != 4) {
      return Integer.MIN_VALUE;
    }
    int ip = 0;
    for (String o : octets) {
      int v;
      try {
        v = Integer.parseInt(o.trim());
      } catch (NumberFormatException badOctet) {
        return Integer.MIN_VALUE;
      }
      if (v < 0 || v > 255) {
        return Integer.MIN_VALUE;
      }
      ip = (ip << 8) | v;
    }
    return ip;
  }

  /** The big-endian network mask for a 0..32 prefix length (0 ⇒ 0, 32 ⇒ 0xFFFFFFFF). */
  private static int maskFor(int prefixLen) {
    return prefixLen == 0 ? 0 : (int) (0xFFFFFFFFL << (32 - prefixLen));
  }
}
