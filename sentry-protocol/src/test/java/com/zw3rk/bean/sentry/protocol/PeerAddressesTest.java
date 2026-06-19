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

import org.junit.jupiter.api.Test;

final class PeerAddressesTest {

  @Test
  void convertsIpv4ToDottedQuad() {
    var shared =
        new com.zw3rk.bean.network.protocols.peersharing.PeerAddress.Ipv4(0x01020304L, 3001);
    PeerAddress out = PeerAddresses.fromShared(shared);
    assertEquals("1.2.3.4", out.host());
    assertEquals(3001, out.port());
  }

  @Test
  void convertsIpv6ToColonHex() {
    // 2001:db8:: (first word set, rest zero).
    var shared =
        new com.zw3rk.bean.network.protocols.peersharing.PeerAddress.Ipv6(
            0x20010db8L, 0L, 0L, 0L, 4001);
    PeerAddress out = PeerAddresses.fromShared(shared);
    assertEquals(4001, out.port());
    assertEquals("2001:db8:0:0:0:0:0:0", out.host());
  }
}
