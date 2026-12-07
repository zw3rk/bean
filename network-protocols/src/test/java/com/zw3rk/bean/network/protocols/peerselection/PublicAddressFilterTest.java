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

  // ---- #163: CGNAT (RFC 6598) shared address space ------------------------------------------

  @Test
  void cgnatSharedAddressSpaceIsRejected() {
    // #163: RFC 6598 CGNAT / carrier-grade-NAT shared range (100.64.0.0/10) — an ISP-internal
    // address a remote peer can NEVER dial. NOT covered by isSiteLocalAddress, so it leaked through
    // the base gate before #163 (the same undialable class the relay-side fix #156 caught). The /10
    // is exactly 100.64.0.0 .. 100.127.255.255.
    assertFalse(PublicAddressFilter.isPublic(ip("100.64.0.0")), "CGNAT /10 lower bound");
    assertFalse(PublicAddressFilter.isPublic(ip("100.64.0.1")), "CGNAT /10 just inside lower");
    assertFalse(PublicAddressFilter.isPublic(ip("100.100.50.50")), "CGNAT /10 interior");
    assertFalse(PublicAddressFilter.isPublic(ip("100.127.255.255")), "CGNAT /10 upper bound");
    // Boundaries: 100.0-100.63 and 100.128-100.255 in the first-octet-100 block are genuinely
    // public.
    assertTrue(PublicAddressFilter.isPublic(ip("100.63.255.255")), "just below the CGNAT /10");
    assertTrue(PublicAddressFilter.isPublic(ip("100.128.0.0")), "just above the CGNAT /10");
    assertTrue(PublicAddressFilter.isPublic(ip("99.64.0.1")), "different first octet is public");
    assertTrue(PublicAddressFilter.isPublic(ip("101.64.0.1")), "different first octet is public");
  }

  // ---- #163: port plausibility (reject ephemeral / implausible source ports) ----------------

  @Test
  void plausibleListeningPortsAreAccepted() {
    assertTrue(PublicAddressFilter.isPlausibleListeningPort(3001), "a real relay listening port");
    assertTrue(PublicAddressFilter.isPlausibleListeningPort(6001), "a real relay listening port");
    assertTrue(PublicAddressFilter.isPlausibleListeningPort(3010), "a real relay listening port");
    assertTrue(PublicAddressFilter.isPlausibleListeningPort(1), "the lowest usable port");
    assertTrue(
        PublicAddressFilter.isPlausibleListeningPort(PublicAddressFilter.EPHEMERAL_PORT_FLOOR - 1),
        "just below the ephemeral floor is still a plausible listening port");
  }

  @Test
  void ephemeralAndImplausiblePortsAreRejected() {
    assertFalse(PublicAddressFilter.isPlausibleListeningPort(0), "port 0 is never a listener");
    assertFalse(
        PublicAddressFilter.isPlausibleListeningPort(PublicAddressFilter.EPHEMERAL_PORT_FLOOR),
        "the ephemeral floor itself is an OS-assigned source port");
    assertFalse(PublicAddressFilter.isPlausibleListeningPort(40000), "an ephemeral source port");
    assertFalse(PublicAddressFilter.isPlausibleListeningPort(49152), "IANA dynamic-range start");
    assertFalse(PublicAddressFilter.isPlausibleListeningPort(65535), "the top ephemeral port");
  }

  // ---- #163: isDialablePeer — address public AND port plausible -----------------------------

  @Test
  void dialablePeerRequiresBothPublicAddressAndPlausiblePort() {
    assertTrue(
        PublicAddressFilter.isDialablePeer(PeerAddress.of(ip("8.8.8.8"), 3001)),
        "public address + listening port is dialable");
    assertFalse(
        PublicAddressFilter.isDialablePeer(PeerAddress.of(ip("100.64.0.1"), 3001)),
        "a CGNAT address is not dialable even on a listening port");
    assertFalse(
        PublicAddressFilter.isDialablePeer(PeerAddress.of(ip("8.8.8.8"), 51000)),
        "a public address on an ephemeral source port is not dialable");
    assertFalse(
        PublicAddressFilter.isDialablePeer(PeerAddress.of(ip("10.0.0.1"), 3001)),
        "an RFC1918 address is not dialable");
    assertFalse(PublicAddressFilter.isDialablePeer(null), "null is never dialable");
  }

  // AD117 (-) and regression: limited broadcast / reserved 240/4 is never a dialable peer.
  @Test
  void broadcastAndReservedV4AreRejected() throws UnknownHostException {
    assertFalse(PublicAddressFilter.isPublic(InetAddress.getByName("255.255.255.255")));
    assertFalse(PublicAddressFilter.isPublic(InetAddress.getByName("240.0.0.1")));
    assertFalse(
        PublicAddressFilter.isDialablePeer(
            PeerAddress.of(InetAddress.getByName("255.255.255.255"), 3001)));
  }

  // AD117 (+): neighbours of the reserved block stay public.
  @Test
  void addressesBesideTheReservedBlockStayPublic() throws UnknownHostException {
    assertTrue(PublicAddressFilter.isPublic(InetAddress.getByName("8.8.8.8")));
    assertTrue(PublicAddressFilter.isPublic(InetAddress.getByName("223.255.255.254")));
  }
}
