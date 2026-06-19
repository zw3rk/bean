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

import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.net.InetAddress;
import java.net.UnknownHostException;
import org.junit.jupiter.api.Test;

/** PS-1: only routable public addresses pass the discovered-peer filter. */
final class PublicAddressFilterTest {

  private static InetAddress ip(String literal) {
    try {
      return InetAddress.getByName(literal); // an IP literal: parsed, never DNS-resolved
    } catch (UnknownHostException e) {
      throw new AssertionError(e);
    }
  }

  @Test
  void routablePublicAddressesPass() {
    assertTrue(PublicAddressFilter.isPublic(ip("8.8.8.8")));
    assertTrue(PublicAddressFilter.isPublic(ip("1.1.1.1")));
    assertTrue(PublicAddressFilter.isPublic(ip("203.0.113.7")));
    assertTrue(PublicAddressFilter.isPublic(ip("2001:4860:4860::8888"))); // public IPv6
  }

  @Test
  void nonRoutableAddressesAreRejected() {
    assertFalse(PublicAddressFilter.isPublic(ip("127.0.0.1")), "loopback");
    assertFalse(PublicAddressFilter.isPublic(ip("0.0.0.0")), "any-local");
    assertFalse(PublicAddressFilter.isPublic(ip("169.254.1.1")), "link-local");
    assertFalse(PublicAddressFilter.isPublic(ip("224.0.0.1")), "multicast");
    assertFalse(PublicAddressFilter.isPublic(ip("10.0.0.1")), "RFC1918 10/8");
    assertFalse(PublicAddressFilter.isPublic(ip("172.16.5.4")), "RFC1918 172.16/12");
    assertFalse(PublicAddressFilter.isPublic(ip("192.168.1.1")), "RFC1918 192.168/16");
    assertFalse(PublicAddressFilter.isPublic(ip("::1")), "IPv6 loopback");
    assertFalse(PublicAddressFilter.isPublic(ip("fe80::1")), "IPv6 link-local");
    assertFalse(PublicAddressFilter.isPublic(ip("fc00::1")), "IPv6 unique-local");
    assertFalse(PublicAddressFilter.isPublic(ip("fd12:3456::1")), "IPv6 unique-local fd");
    assertFalse(PublicAddressFilter.isPublic((InetAddress) null), "null");
  }

  @Test
  void peerAddressOverloadDerivesTheAddress() {
    assertTrue(PublicAddressFilter.isPublic(PeerAddress.of(ip("8.8.8.8"), 3001)));
    assertFalse(PublicAddressFilter.isPublic(PeerAddress.of(ip("127.0.0.1"), 3001)));
    assertFalse(PublicAddressFilter.isPublic((PeerAddress) null));
  }
}
