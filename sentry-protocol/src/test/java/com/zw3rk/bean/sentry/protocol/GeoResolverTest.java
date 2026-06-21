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

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.sentry.protocol.GeoResolver.GeoData;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * Behaviour of {@link GeoResolver} via a {@link BundledGeoResolver} over a small, in-test CSV:
 * exact-match, longest-prefix selection, private→ZZ, no-match→UNKNOWN, and IPv4 parsing. Privacy:
 * the resolver only ever yields the coarse {@link GeoData} (ASN + org + 2-letter country).
 */
final class GeoResolverTest {

  // CIDR,ASN,ORG,CC — a /16 with a more-specific /24 nested inside it to exercise longest-prefix.
  private static final String CSV =
      """
      # in-test sample
      203.0.113.0/24,64500,TestNetOrg,US
      198.51.100.0/16,64501,WideOrg,GB
      198.51.50.0/24,64502,NarrowOrg,DE
      """;

  private static GeoResolver resolver() throws IOException {
    return BundledGeoResolver.loadFrom(
        new ByteArrayInputStream(CSV.getBytes(StandardCharsets.UTF_8)));
  }

  @Test
  void exactRangeMatchResolvesAsnOrgAndCountry() throws IOException {
    GeoData g = resolver().resolve("203.0.113.42");
    assertEquals(64500L, g.asn());
    assertEquals("TestNetOrg", g.asnOrg());
    assertEquals("US", g.countryCode());
  }

  @Test
  void longestPrefixWins() throws IOException {
    GeoResolver r = resolver();
    // 198.51.50.7 matches BOTH 198.51.0.0/16 (WideOrg) and 198.51.50.0/24 (NarrowOrg) — the /24
    // wins.
    GeoData narrow = r.resolve("198.51.50.7");
    assertEquals(64502L, narrow.asn());
    assertEquals("NarrowOrg", narrow.asnOrg());
    assertEquals("DE", narrow.countryCode());
    // An address inside the /16 but outside the /24 falls back to the wider WideOrg row.
    GeoData wide = r.resolve("198.51.200.7");
    assertEquals(64501L, wide.asn());
    assertEquals("GB", wide.countryCode());
  }

  @Test
  void privateRangesResolveToZZ() throws IOException {
    GeoResolver r = resolver();
    for (String priv :
        new String[] {"10.1.2.3", "172.16.0.1", "192.168.1.1", "127.0.0.1", "169.254.0.1"}) {
      GeoData g = r.resolve(priv);
      assertEquals("ZZ", g.countryCode(), priv + " should be private (ZZ)");
      assertEquals(0L, g.asn(), priv + " has no public ASN");
      assertEquals("", g.asnOrg(), priv + " has no org");
    }
  }

  @Test
  void ipv6LoopbackAndLinkLocalAndUniqueLocalAreZZ() throws IOException {
    GeoResolver r = resolver();
    assertEquals("ZZ", r.resolve("::1").countryCode()); // loopback
    assertEquals("ZZ", r.resolve("fe80::1").countryCode()); // link-local
    assertEquals("ZZ", r.resolve("fc00::1").countryCode()); // unique-local fc00::/7
    assertEquals("ZZ", r.resolve("fd12:3456::1").countryCode()); // unique-local
  }

  @Test
  void noMatchPublicAddressIsUnknown() throws IOException {
    // A public IPv4 not in the dataset → UNKNOWN (not ZZ — it is routable, just unlabelled).
    GeoData g = resolver().resolve("1.2.3.4");
    assertEquals(GeoData.UNKNOWN, g);
  }

  @Test
  void publicIpv6NotInDatasetIsUnknown() throws IOException {
    // A public IPv6 (the bundled core is IPv4-only) → UNKNOWN, never a crash.
    assertEquals(GeoData.UNKNOWN, resolver().resolve("2606:4700:4700::1111"));
  }

  @Test
  void malformedAndEmptyInputsAreUnknownNotThrown() throws IOException {
    GeoResolver r = resolver();
    assertEquals(GeoData.UNKNOWN, r.resolve(""));
    assertEquals(GeoData.UNKNOWN, r.resolve("not-an-ip-or-host-zzz.invalid"));
    assertEquals(GeoData.UNKNOWN, r.resolve("999.999.999.999"));
  }

  @Test
  void noneResolverAlwaysUnknown() {
    assertEquals(GeoData.UNKNOWN, GeoResolver.NONE.resolve("203.0.113.42"));
  }

  @Test
  void geoDataNormalisesNullLabels() {
    GeoData g = new GeoData(7L, null, null);
    assertEquals("", g.asnOrg());
    assertEquals("", g.countryCode());
  }
}
