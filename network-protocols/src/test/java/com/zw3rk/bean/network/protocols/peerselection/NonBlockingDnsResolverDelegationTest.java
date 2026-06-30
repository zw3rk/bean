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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * TP-4 routing: only A/AAAA {@link RelayAccessPoint.Domain}s ride the UDP fast path. A literal
 * {@link RelayAccessPoint.Address} passes through unchanged; {@link RelayAccessPoint.SrvDomain} and
 * the "no system nameservers" case both delegate to the fallback resolver (the correctness safety
 * net).
 */
final class NonBlockingDnsResolverDelegationTest {

  /** Records the last relay it was asked to resolve and returns a fixed sentinel. */
  private static final class RecordingFallback implements DnsResolver {
    RelayAccessPoint lastRelay;
    final List<PeerAddress> sentinel = List.of(PeerAddress.of(InetAddress.getLoopbackAddress(), 7));

    @Override
    public List<PeerAddress> resolve(RelayAccessPoint relay) {
      this.lastRelay = relay;
      return sentinel;
    }
  }

  private static PeerAddress peer(String ip, int port) {
    try {
      return PeerAddress.of(InetAddress.getByName(ip), port);
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }

  @Test
  void literalAddressPassesThroughWithoutDelegating() {
    RecordingFallback fallback = new RecordingFallback();
    NonBlockingDnsResolver resolver =
        new NonBlockingDnsResolver(
            500,
            fallback,
            () -> {
              throw new AssertionError("a literal address must not touch DNS");
            });

    PeerAddress p = peer("203.0.113.5", 3001);
    List<PeerAddress> result = resolver.resolve(new RelayAccessPoint.Address(p));

    assertEquals(List.of(p), result);
    assertSame(null, fallback.lastRelay, "a literal address is never delegated");
  }

  @Test
  void srvDomainDelegatesToFallback() {
    RecordingFallback fallback = new RecordingFallback();
    NonBlockingDnsResolver resolver = new NonBlockingDnsResolver(500, fallback, List::of);

    RelayAccessPoint.SrvDomain srv = new RelayAccessPoint.SrvDomain("_cardano._tcp.relays.example");
    List<PeerAddress> result = resolver.resolve(srv);

    assertEquals(fallback.sentinel, result, "SRV is out of the fast path — delegated verbatim");
    assertSame(srv, fallback.lastRelay, "the SRV relay is delegated unchanged");
  }

  @Test
  void domainDelegatesWhenNoSystemNameservers() {
    RecordingFallback fallback = new RecordingFallback();
    // No nameservers (e.g. the sun.net.dns internal API is not exported) — must delegate, not UDP.
    NonBlockingDnsResolver resolver =
        new NonBlockingDnsResolver(500, fallback, List::<InetSocketAddress>of);

    RelayAccessPoint.Domain d = new RelayAccessPoint.Domain("relay.example", 3001);
    List<PeerAddress> result = resolver.resolve(d);

    assertEquals(fallback.sentinel, result);
    assertSame(d, fallback.lastRelay, "the domain is delegated when there is no UDP path");
  }

  @Test
  void noFallbackYieldsEmptyRatherThanThrowing() {
    NonBlockingDnsResolver resolver =
        new NonBlockingDnsResolver(500, null, List::<InetSocketAddress>of);
    List<PeerAddress> result = resolver.resolve(new RelayAccessPoint.Domain("relay.example", 3001));
    assertTrue(result.isEmpty(), "a null fallback degrades to empty, never throws");
  }
}
