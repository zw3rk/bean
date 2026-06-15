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
package com.zw3rk.bean.network.protocols.peersharing;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.InetSocketAddress;
import org.junit.jupiter.api.Test;

/**
 * Tests {@link PeerAddress}'s raw-bytes + {@link InetSocketAddress} conversion (the dialler seam).
 */
final class PeerAddressTest {

  @Test
  void ipv4ConvertsToDottedSocketAddress() {
    InetSocketAddress sa =
        new PeerAddress.Ipv4(0x7F000001L, 3001).socketAddress(); // 127.0.0.1:3001
    assertArrayEquals(new byte[] {127, 0, 0, 1}, sa.getAddress().getAddress());
    assertEquals(3001, sa.getPort());
    assertEquals("127.0.0.1", sa.getAddress().getHostAddress());
  }

  @Test
  void ipv6ConvertsToSixteenByteSocketAddress() {
    // ::1 (loopback) = word4 == 1, all others 0.
    InetSocketAddress sa = new PeerAddress.Ipv6(0L, 0L, 0L, 1L, 443).socketAddress();
    byte[] expected = new byte[16];
    expected[15] = 1;
    assertArrayEquals(expected, sa.getAddress().getAddress());
    assertEquals(443, sa.getPort());
  }
}
