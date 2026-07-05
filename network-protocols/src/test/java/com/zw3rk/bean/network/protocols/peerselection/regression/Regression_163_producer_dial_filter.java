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
package com.zw3rk.bean.network.protocols.peerselection.regression;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.peerselection.PeerSharingDiscovery;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Regression for #163 (B5) — the PRODUCER-side dialability filter. The load-bearing producer
 * diffusion path blends PeerSharing-discovered relays into its follow set ({@code FullNodeMain} →
 * {@code SharedPeerBlend.blend} ← {@link PeerSharingDiscovery#poolSupplier}). Discovered peers are
 * admitted only through {@link PeerSharingDiscovery}'s {@code admit} gate, which delegated to
 * {@code PublicAddressFilter.isPublic} — and that gate had the SAME hole the relay side (#156) had:
 * it rejected RFC1918/loopback/ULA but NOT the RFC 6598 CGNAT range (100.64.0.0/10) and NOT
 * ephemeral / implausible SOURCE ports. So the producer auditioned undialable peers until {@code
 * PeerHealthMonitor} evicted them, wasting diffusion-reach slots.
 *
 * <p>Before the fix, the CGNAT peer and the public-address-on-an-ephemeral-source-port peer were
 * both admitted into the discovered pool (and would be blended into the follow set). After the fix,
 * {@code admit} drops the whole undialable class while still admitting a genuine public relay
 * listening address.
 */
final class Regression_163_producer_dial_filter {

  /** A genuine public relay: routable IPv4 + a stable low listening port. */
  private static PeerAddress publicListener(int lastOctet, int port) {
    return new PeerAddress.Ipv4(0x08080800L + lastOctet, port); // 8.8.8.x
  }

  /** A CGNAT / RFC 6598 shared-range address (100.64.0.0/10) — never dialable from the internet. */
  private static PeerAddress cgnat(int lastOctet) {
    return new PeerAddress.Ipv4(0x64400000L + lastOctet, 3001); // 100.64.0.x
  }

  /** A fake querier that shares a fixed reply for every peer it is asked. */
  private static PeerSharingDiscovery.PeerSharingQuerier sharing(List<PeerAddress> reply) {
    return (from, amount) -> reply.size() > amount ? List.copyOf(reply.subList(0, amount)) : reply;
  }

  @Test
  void producerDiscoveryDropsCgnatAndEphemeralPortPeers() {
    PeerAddress goodRelay = publicListener(1, 3001); // dialable — public addr + listening port
    PeerAddress cgnatPeer = cgnat(9); // undialable — CGNAT source address
    PeerAddress ephemeralPortPeer = publicListener(2, 51000); // undialable — ephemeral source port

    PeerSharingDiscovery discovery =
        PeerSharingDiscovery.builder(sharing(List.of(goodRelay, cgnatPeer, ephemeralPortPeer)))
            // The established peer we ask (an RFC1918 asker is fine — only the SHARED results are
            // gated).
            .established(() -> Set.of(new PeerAddress.Ipv4(0x0A000001L, 3001)))
            .known(Set::of)
            .self(Set.of())
            .maxPool(64)
            .build();

    discovery.discoverOnce(10);

    Set<PeerAddress> pool = discovery.discovered();
    assertTrue(pool.contains(goodRelay), "a genuine public relay listening address is admitted");
    assertFalse(
        pool.contains(cgnatPeer),
        "a CGNAT (RFC 6598) shared-range address is dropped — no remote peer can dial it (#163)");
    assertFalse(
        pool.contains(ephemeralPortPeer),
        "a public address on an ephemeral SOURCE port is dropped — it is not a dialable listener"
            + " (#163)");
  }
}
