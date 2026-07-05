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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.net.InetAddress;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link PublicPeerFilter} — the PS-1 public-only address gate (#98). A relay may
 * only gossip genuinely public, dialable peers; it must NEVER share a private, loopback,
 * link-local, RFC1918, or fly-6PN ({@code fdaa::/16}) address.
 *
 * <p>Positive: routable public IPv4/IPv6 pass. Negative: every non-public class is rejected —
 * loopback, RFC1918 (all three blocks), link-local, IPv6 unique-local (incl. the fly swarm ULA),
 * multicast, and the wildcard address.
 */
final class PublicPeerFilterTest {

  private static InetAddress ip(String literal) throws Exception {
    return InetAddress.getByName(literal); // a literal — no DNS lookup
  }

  // ---- public (shareable) --------------------------------------------------------------------

  @Test
  void routablePublicIpv4AndIpv6ArePublic() throws Exception {
    assertTrue(PublicPeerFilter.isPublicDialable(ip("1.2.3.4")), "a routable public IPv4");
    assertTrue(PublicPeerFilter.isPublicDialable(ip("8.8.8.8")), "a routable public IPv4");
    assertTrue(PublicPeerFilter.isPublicDialable(ip("203.0.113.7")), "a routable public IPv4");
    assertTrue(PublicPeerFilter.isPublicDialable(ip("2606:4700:4700::1111")), "a public IPv6");
  }

  // ---- non-public (never shared) -------------------------------------------------------------

  @Test
  void loopbackIsNotPublic() throws Exception {
    assertFalse(PublicPeerFilter.isPublicDialable(ip("127.0.0.1")), "IPv4 loopback");
    assertFalse(PublicPeerFilter.isPublicDialable(ip("::1")), "IPv6 loopback");
  }

  @Test
  void rfc1918PrivateIpv4IsNotPublic() throws Exception {
    assertFalse(PublicPeerFilter.isPublicDialable(ip("10.0.0.9")), "10.0.0.0/8");
    assertFalse(PublicPeerFilter.isPublicDialable(ip("172.16.5.5")), "172.16.0.0/12");
    assertFalse(PublicPeerFilter.isPublicDialable(ip("172.31.255.254")), "172.16.0.0/12 upper");
    assertFalse(PublicPeerFilter.isPublicDialable(ip("192.168.1.1")), "192.168.0.0/16");
  }

  @Test
  void linkLocalIsNotPublic() throws Exception {
    assertFalse(PublicPeerFilter.isPublicDialable(ip("169.254.1.1")), "IPv4 link-local");
    assertFalse(PublicPeerFilter.isPublicDialable(ip("fe80::1")), "IPv6 link-local");
  }

  @Test
  void ipv6UniqueLocalIncludingFlySwarmUlaIsNotPublic() throws Exception {
    assertFalse(PublicPeerFilter.isPublicDialable(ip("fdaa:0:1234::5")), "the fly 6PN swarm ULA");
    assertFalse(PublicPeerFilter.isPublicDialable(ip("fd00::1")), "fd00::/8 ULA");
    assertFalse(PublicPeerFilter.isPublicDialable(ip("fc00::1")), "fc00::/7 ULA lower bound");
  }

  @Test
  void multicastAndWildcardAreNotPublic() throws Exception {
    assertFalse(PublicPeerFilter.isPublicDialable(ip("224.0.0.1")), "IPv4 multicast");
    assertFalse(PublicPeerFilter.isPublicDialable(ip("ff02::1")), "IPv6 multicast");
    assertFalse(PublicPeerFilter.isPublicDialable(ip("0.0.0.0")), "the IPv4 wildcard");
    assertFalse(PublicPeerFilter.isPublicDialable(ip("::")), "the IPv6 wildcard");
  }

  @Test
  void cgnatSharedAddressSpaceIsNotPublic() throws Exception {
    // #156: RFC 6598 CGNAT / carrier-grade NAT shared address space (100.64.0.0/10) — an
    // ISP-internal address a remote peer can NEVER dial. Not covered by isSiteLocalAddress, so it
    // leaked through the base gate before #156. The dominant undialable class magic-164 gossip
    // returns.
    assertFalse(PublicPeerFilter.isPublicDialable(ip("100.64.0.1")), "100.64.0.0/10 lower bound");
    assertFalse(PublicPeerFilter.isPublicDialable(ip("100.100.50.50")), "100.64.0.0/10 interior");
    assertFalse(
        PublicPeerFilter.isPublicDialable(ip("100.127.255.254")), "100.64.0.0/10 upper bound");
    // The /10 is exactly 100.64–100.127: 100.0–100.63 and 100.128–100.255 are genuinely public.
    assertTrue(PublicPeerFilter.isPublicDialable(ip("100.63.255.255")), "just below the CGNAT /10");
    assertTrue(PublicPeerFilter.isPublicDialable(ip("100.128.0.1")), "just above the CGNAT /10");
    assertTrue(PublicPeerFilter.isPublicDialable(ip("99.64.0.1")), "different first octet");
  }

  @Test
  void nullIsNeverPublic() {
    assertFalse(PublicPeerFilter.isPublicDialable((InetAddress) null));
    assertFalse(PublicPeerFilter.isPublicDialable((PeerAddress) null));
  }

  // ---- the PeerAddress overload (raw-bytes path, no DNS) --------------------------------------

  @Test
  void peerAddressOverloadAgreesWithTheInetAddressGate() throws Exception {
    assertTrue(
        PublicPeerFilter.isPublicDialable(PeerAddress.of(ip("1.2.3.4"), 3001)),
        "a public IPv4 PeerAddress is shareable");
    assertTrue(
        PublicPeerFilter.isPublicDialable(PeerAddress.of(ip("2606:4700::1111"), 3001)),
        "a public IPv6 PeerAddress is shareable");
    assertFalse(
        PublicPeerFilter.isPublicDialable(PeerAddress.of(ip("10.0.0.9"), 3001)),
        "an RFC1918 PeerAddress is not shareable");
    assertFalse(
        PublicPeerFilter.isPublicDialable(PeerAddress.of(ip("fdaa:0:1234::5"), 3001)),
        "a fly-6PN swarm PeerAddress is not shareable");
    assertFalse(
        PublicPeerFilter.isPublicDialable(PeerAddress.of(ip("127.0.0.1"), 3001)),
        "a loopback PeerAddress is not shareable");
  }
}
