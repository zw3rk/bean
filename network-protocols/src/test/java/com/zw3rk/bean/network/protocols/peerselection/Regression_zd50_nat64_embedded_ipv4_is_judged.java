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
package com.zw3rk.bean.network.protocols.peerselection;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import org.junit.jupiter.api.Test;

/**
 * ZD50: a NAT64 address embeds an IPv4 address; one that embeds a private/loopback/CGNAT address
 * passed the dial gate as "public", steering the node at an internal host through a gateway.
 */
final class Regression_zd50_nat64_embedded_ipv4_is_judged {

  private static InetAddress v6(String literal) throws Exception {
    return InetAddress.getByName(literal);
  }

  @Test
  void nat64OfAPrivateOrLoopbackOrCgnatV4IsRejected() throws Exception {
    assertFalse(PublicAddressFilter.isPublic(v6("64:ff9b::a00:1"))); // 10.0.0.1
    assertFalse(PublicAddressFilter.isPublic(v6("64:ff9b::c0a8:101"))); // 192.168.1.1
    assertFalse(PublicAddressFilter.isPublic(v6("64:ff9b::7f00:1"))); // 127.0.0.1
    assertFalse(PublicAddressFilter.isPublic(v6("64:ff9b::6440:1"))); // 100.64.0.1 (CGNAT)
    assertFalse(PublicAddressFilter.isPublic(v6("64:ff9b::a9fe:1"))); // 169.254.0.1
  }

  @Test
  void localUseNat64PrefixIsRejected() throws Exception {
    assertFalse(PublicAddressFilter.isPublic(v6("64:ff9b:1::1")));
    assertFalse(PublicAddressFilter.isPublic(v6("64:ff9b:1:ffff::1")));
  }

  @Test
  void nat64OfAPublicV4AndOrdinaryV6StayPublic() throws Exception {
    assertTrue(PublicAddressFilter.isPublic(v6("64:ff9b::808:808"))); // 8.8.8.8
    assertTrue(PublicAddressFilter.isPublic(v6("2606:4700:4700::1111")));
    assertTrue(PublicAddressFilter.isPublic(v6("64:ff9a::a00:1"))); // not the NAT64 prefix
  }
}
