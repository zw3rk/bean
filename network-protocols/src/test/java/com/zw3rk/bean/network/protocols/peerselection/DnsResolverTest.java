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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.peerselection.LedgerPeers.LedgerPeersKind;
import com.zw3rk.bean.network.protocols.peerselection.LedgerPeers.PoolRelays;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Tests DNS resolution of relays + the ledger-peer discovery bridge. */
final class DnsResolverTest {

  // ---- PeerAddress round-trip (socketAddress ↔ of) ----------------------------------------

  @Test
  void peerAddressSocketRoundTrip() {
    PeerAddress v4 = new PeerAddress.Ipv4(0x7F000001L, 3001);
    assertEquals(v4, PeerAddress.of(v4.socketAddress().getAddress(), 3001));
    PeerAddress v6 = new PeerAddress.Ipv6(1L, 2L, 3L, 4L, 443);
    assertEquals(v6, PeerAddress.of(v6.socketAddress().getAddress(), 443));
  }

  // ---- SystemDnsResolver (live JDK) -------------------------------------------------------

  @Test
  void addressRelayPassesThrough() {
    PeerAddress peer = new PeerAddress.Ipv4(0x01020304L, 3001);
    assertEquals(
        List.of(peer), new SystemDnsResolver().resolve(new RelayAccessPoint.Address(peer)));
  }

  @Test
  void localhostDomainResolves() {
    // "localhost" reliably resolves to a loopback address on any host.
    List<PeerAddress> peers =
        new SystemDnsResolver().resolve(new RelayAccessPoint.Domain("localhost", 3001));
    assertFalse(peers.isEmpty(), "localhost must resolve");
    assertTrue(peers.stream().allMatch(p -> p.port() == 3001), "the relay port is carried through");
  }

  @Test
  void unresolvableDomainYieldsEmpty() {
    // .invalid is reserved (RFC 6761) to never resolve.
    assertTrue(
        new SystemDnsResolver()
            .resolve(new RelayAccessPoint.Domain("no.such.host.invalid", 3001))
            .isEmpty());
  }

  // ---- LedgerPeerDiscovery (sample + resolve), with a fake resolver -----------------------

  @Test
  void discoverSamplesAndResolvesToAddresses() {
    PeerAddress addrA = new PeerAddress.Ipv4(0x0A000001L, 3001);
    PeerAddress addrB = new PeerAddress.Ipv4(0x0A000002L, 3001);
    // Fake resolver: each pool's single domain relay maps to one fixed address.
    Map<String, PeerAddress> dns = Map.of("relay-a", addrA, "relay-b", addrB);
    DnsResolver resolver =
        relay ->
            relay instanceof RelayAccessPoint.Domain d && dns.containsKey(d.name())
                ? List.of(dns.get(d.name()))
                : List.of();

    List<PoolRelays> pools =
        List.of(
            new PoolRelays(
                Rational.of(1, 2), List.of(new RelayAccessPoint.Domain("relay-a", 3001))),
            new PoolRelays(
                Rational.of(1, 2), List.of(new RelayAccessPoint.Domain("relay-b", 3001))));

    Set<PeerAddress> discovered =
        LedgerPeerDiscovery.discover(
            new java.util.Random(7), pools, 50, LedgerPeersKind.ALL, resolver);

    // Over 50 draws of a 50/50 distribution both pools (hence both resolved addresses) appear.
    assertEquals(Set.of(addrA, addrB), discovered);
  }
}
