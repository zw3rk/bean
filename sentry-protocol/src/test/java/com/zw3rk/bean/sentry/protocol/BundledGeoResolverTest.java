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
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.zw3rk.bean.sentry.protocol.GeoResolver.GeoData;
import org.junit.jupiter.api.Test;

/** The bundled sample CSV must load off the classpath and resolve its well-known rows. */
final class BundledGeoResolverTest {

  @Test
  void loadsBundledSampleFromClasspath() {
    BundledGeoResolver r = BundledGeoResolver.load();
    assertNotNull(r, "bundled resolver should load the classpath sample CSV");
  }

  @Test
  void resolvesKnownPublicRangesFromTheBundledSample() {
    BundledGeoResolver r = BundledGeoResolver.load();

    GeoData cloudflare = r.resolve("1.1.1.2"); // inside 1.1.1.0/24
    assertEquals(13335L, cloudflare.asn());
    assertEquals("US", cloudflare.countryCode());

    GeoData google = r.resolve("8.8.8.8"); // inside 8.8.8.0/24
    assertEquals(15169L, google.asn());
    assertEquals("Google", google.asnOrg());
    assertEquals("US", google.countryCode());

    GeoData hetzner = r.resolve("88.198.10.20"); // inside 88.198.0.0/16
    assertEquals(24940L, hetzner.asn());
    assertEquals("DE", hetzner.countryCode());
  }

  @Test
  void bundledLongestPrefixSelectsTheMostSpecificRow() {
    // The sample has both 1.1.1.0/24 (Cloudflare, "Cloudflare") and 1.1.1.1/32 (Cloudflare,
    // "Cloudflare DNS"); the /32 must win for that exact address.
    BundledGeoResolver r = BundledGeoResolver.load();
    assertEquals("Cloudflare DNS", r.resolve("1.1.1.1").asnOrg());
    assertEquals("Cloudflare", r.resolve("1.1.1.2").asnOrg());
  }

  @Test
  void privateRangeIsZZAgainstTheBundledSample() {
    assertEquals("ZZ", BundledGeoResolver.load().resolve("10.0.0.5").countryCode());
  }

  @Test
  void unknownPublicAddressIsUnknown() {
    // 192.0.2.0/24 is TEST-NET-1, never in the sample → UNKNOWN.
    assertEquals(GeoData.UNKNOWN, BundledGeoResolver.load().resolve("192.0.2.1"));
  }
}
