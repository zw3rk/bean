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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import org.junit.jupiter.api.Test;

/**
 * AD64: an IPv6 address embedding a non-public IPv4 (IPv4-mapped {@code ::ffff:a.b.c.d} or
 * IPv4-compatible {@code ::a.b.c.d}) must be judged by the embedded IPv4. The addresses are built
 * from raw bytes ({@link Inet6Address#getByAddress(String, byte[], int)} keeps the 16-byte form);
 * no DNS is involved.
 */
final class Regression_ad64_mapped_ipv6_ssrf {

  private static InetAddress mapped(int a, int b, int c, int d) throws Exception {
    byte[] v6 = new byte[16];
    v6[10] = (byte) 0xFF;
    v6[11] = (byte) 0xFF;
    v6[12] = (byte) a;
    v6[13] = (byte) b;
    v6[14] = (byte) c;
    v6[15] = (byte) d;
    return Inet6Address.getByAddress(null, v6, 0);
  }

  private static InetAddress compat(int a, int b, int c, int d) throws Exception {
    byte[] v6 = new byte[16];
    v6[12] = (byte) a;
    v6[13] = (byte) b;
    v6[14] = (byte) c;
    v6[15] = (byte) d;
    return Inet6Address.getByAddress(null, v6, 0);
  }

  /** AD64 negative: mapped and compatible loopback/private/link-local/special-use are refused. */
  @Test
  void mappedAndCompatNonPublicIpv4AreRefused() throws Exception {
    int[][] bad = {
      {127, 0, 0, 1}, {10, 0, 0, 1}, {172, 16, 5, 5}, {192, 168, 1, 1}, {169, 254, 169, 254},
      {100, 64, 0, 1}, {0, 0, 0, 0}, {224, 0, 0, 1}, {240, 0, 0, 1}
    };
    for (int[] a : bad) {
      InetAddress m = mapped(a[0], a[1], a[2], a[3]);
      assertTrue(m instanceof Inet6Address, "constructed form must stay 16 bytes");
      assertFalse(MithrilFetchPolicy.isPublicUnicast(m), "mapped " + m);
      assertFalse(
          MithrilFetchPolicy.isPublicUnicast(compat(a[0], a[1], a[2], a[3])), "compat " + a[0]);
    }
    assertFalse(MithrilFetchPolicy.isPublicUnicast(compat(0, 0, 0, 1)), "::1");
    assertFalse(MithrilFetchPolicy.isPublicUnicast(compat(0, 0, 0, 0)), "::");
  }

  /** AD64 positive: a mapped public IPv4 and an ordinary public IPv6 are still accepted. */
  @Test
  void mappedPublicIpv4AndPlainPublicIpv6AreAccepted() throws Exception {
    assertTrue(MithrilFetchPolicy.isPublicUnicast(mapped(8, 8, 8, 8)));
    assertTrue(MithrilFetchPolicy.isPublicUnicast(InetAddress.getByAddress(new byte[] {
        0x26, 0x06, 0x47, 0x00, 0x47, 0x00, 0, 0, 0, 0, 0, 0, 0x11, 0x11, 0x11, 0x11})));
    assertTrue(MithrilFetchPolicy.isPublicUnicast(InetAddress.getByAddress(new byte[] {8, 8, 8, 8})));
  }

  /** AD64 regression: a resolver answering ::ffff:127.0.0.1 fails validation (no dial). */
  @Test
  void validateRefusesAResolverAnsweringMappedLoopback() throws Exception {
    InetAddress loopback = mapped(127, 0, 0, 1);
    assertThrows(
        Exception.class,
        () ->
            MithrilFetchPolicy.validate(
                URI.create("https://agg.example/o"), host -> new InetAddress[] {loopback}));
  }
}
