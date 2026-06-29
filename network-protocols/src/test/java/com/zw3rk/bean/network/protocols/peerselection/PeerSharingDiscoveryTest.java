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

import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Tests {@link PeerSharingDiscovery} — the client-side discovery component (#100) that asks
 * established peers (over the PeerSharing mini-protocol, id 10) for more peers and feeds the
 * routable results into the dialed pool. Drives it against an in-memory {@link
 * PeerSharingDiscovery.PeerSharingQuerier} (no sockets), asserting the policy: the pool grows with
 * the shared addresses, deduped against what we already know, self-excluded,
 * recently-failed-excluded and non-public-excluded, while a peer that declines sharing is never
 * asked.
 */
final class PeerSharingDiscoveryTest {

  /** A routable public test peer (8.8.8.n) — discovery only admits public addresses (PS-1). */
  private static PeerAddress publicPeer(int n) {
    return new PeerAddress.Ipv4(0x08080800L + n, 3001);
  }

  /** An RFC1918 private test peer (10.x) — used as an established asker / a non-public reject. */
  private static PeerAddress privatePeer(int n) {
    return new PeerAddress.Ipv4(0x0A000000L + n, 3001);
  }

  private static Set<PeerAddress> set(PeerAddress... ps) {
    return new LinkedHashSet<>(List.of(ps));
  }

  /**
   * A fake querier returning a fixed reply for every willing peer; records which peers it was
   * asked, and may decline (return absent) for the unwilling set.
   */
  private static final class FakeQuerier implements PeerSharingDiscovery.PeerSharingQuerier {
    final List<PeerAddress> reply;
    final Set<PeerAddress> unwilling;
    final List<PeerAddress> asked = new ArrayList<>();

    FakeQuerier(List<PeerAddress> reply, Set<PeerAddress> unwilling) {
      this.reply = reply;
      this.unwilling = unwilling;
    }

    @Override
    public List<PeerAddress> requestPeers(PeerAddress from, int amount) {
      asked.add(from);
      if (unwilling.contains(from)) {
        return List.of(); // declined — a peer that did not negotiate PeerSharing shares nothing
      }
      return reply.size() > amount ? List.copyOf(reply.subList(0, amount)) : reply;
    }

    @Override
    public boolean isWilling(PeerAddress peer) {
      return !unwilling.contains(peer);
    }
  }

  @Test
  void discoversPublicPeersFromAnEstablishedPeer() {
    FakeQuerier q = new FakeQuerier(List.of(publicPeer(1), publicPeer(2), publicPeer(3)), set());
    PeerSharingDiscovery d =
        PeerSharingDiscovery.builder(q)
            .established(() -> set(privatePeer(10)))
            .known(Set::of)
            .self(Set.of())
            .maxPool(64)
            .build();

    d.discoverOnce(10);

    assertTrue(
        d.discovered().containsAll(set(publicPeer(1), publicPeer(2), publicPeer(3))),
        "shared public peers joined the discovered pool");
    assertEquals(List.of(privatePeer(10)), q.asked, "asked the established peer for peers");
  }

  @Test
  void excludesAlreadyKnownPeers() {
    FakeQuerier q = new FakeQuerier(List.of(publicPeer(1), publicPeer(2)), set());
    PeerSharingDiscovery d =
        PeerSharingDiscovery.builder(q)
            .established(() -> set(privatePeer(10)))
            .known(() -> set(publicPeer(1))) // we already dial publicPeer(1)
            .self(Set.of())
            .maxPool(64)
            .build();

    d.discoverOnce(10);

    assertFalse(d.discovered().contains(publicPeer(1)), "an already-known peer is not re-added");
    assertTrue(d.discovered().contains(publicPeer(2)), "the genuinely new peer is added");
  }

  @Test
  void excludesSelf() {
    PeerAddress self = publicPeer(7);
    FakeQuerier q = new FakeQuerier(List.of(self, publicPeer(8)), set());
    PeerSharingDiscovery d =
        PeerSharingDiscovery.builder(q)
            .established(() -> set(privatePeer(10)))
            .known(Set::of)
            .self(Set.of(self)) // a peer may share OUR address back — never add ourselves
            .maxPool(64)
            .build();

    d.discoverOnce(10);

    assertFalse(d.discovered().contains(self), "our own advertised address is excluded");
    assertTrue(d.discovered().contains(publicPeer(8)));
  }

  @Test
  void excludesNonPublicAddresses() {
    // A malicious peer shares a loopback / RFC1918 address to steer us at an internal host (PS-1).
    FakeQuerier q = new FakeQuerier(List.of(privatePeer(20), publicPeer(1)), set());
    PeerSharingDiscovery d =
        PeerSharingDiscovery.builder(q)
            .established(() -> set(privatePeer(10)))
            .known(Set::of)
            .self(Set.of())
            .maxPool(64)
            .build();

    d.discoverOnce(10);

    assertFalse(d.discovered().contains(privatePeer(20)), "a non-public shared address is dropped");
    assertTrue(d.discovered().contains(publicPeer(1)));
  }

  @Test
  void doesNotAskAPeerThatDeclinesSharing() {
    // The only established peer declined PeerSharing in the handshake — never ask it.
    PeerAddress unwilling = privatePeer(10);
    FakeQuerier q = new FakeQuerier(List.of(publicPeer(1)), set(unwilling));
    PeerSharingDiscovery d =
        PeerSharingDiscovery.builder(q)
            .established(() -> set(unwilling))
            .known(Set::of)
            .self(Set.of())
            .maxPool(64)
            .build();

    d.discoverOnce(10);

    assertTrue(q.asked.isEmpty(), "an unwilling peer is never asked (avoids a connection reset)");
    assertTrue(d.discovered().isEmpty(), "nothing discovered from a peer that won't share");
  }

  @Test
  void excludesRecentlyFailedPeers() {
    FakeQuerier q = new FakeQuerier(List.of(publicPeer(1), publicPeer(2)), set());
    PeerSharingDiscovery d =
        PeerSharingDiscovery.builder(q)
            .established(() -> set(privatePeer(10)))
            .known(Set::of)
            .self(Set.of())
            .maxPool(64)
            .build();

    d.recordFailure(publicPeer(1)); // publicPeer(1) just failed to connect — hold it out

    d.discoverOnce(10);

    assertFalse(
        d.discovered().contains(publicPeer(1)), "a recently-failed peer is not re-discovered");
    assertTrue(d.discovered().contains(publicPeer(2)));
  }

  @Test
  void capsThePoolAtMaxAndDedupesAcrossRounds() {
    FakeQuerier q = new FakeQuerier(List.of(publicPeer(1), publicPeer(2), publicPeer(3)), set());
    PeerSharingDiscovery d =
        PeerSharingDiscovery.builder(q)
            .established(() -> set(privatePeer(10)))
            .known(Set::of)
            .self(Set.of())
            .maxPool(2) // pool capped at 2
            .build();

    d.discoverOnce(10);
    int afterFirst = d.discovered().size();
    d.discoverOnce(10); // a second round re-shares the same peers
    int afterSecond = d.discovered().size();

    assertEquals(2, afterFirst, "the pool is capped at maxPool");
    assertEquals(2, afterSecond, "re-sharing the same peers does not grow the pool (deduped)");
  }

  @Test
  void quiescentWhenNoEstablishedPeers() {
    FakeQuerier q = new FakeQuerier(List.of(publicPeer(1)), set());
    PeerSharingDiscovery d =
        PeerSharingDiscovery.builder(q)
            .established(Set::of) // nobody connected to ask
            .known(Set::of)
            .self(Set.of())
            .maxPool(64)
            .build();

    d.discoverOnce(10);

    assertTrue(q.asked.isEmpty(), "no established peer → nothing asked");
    assertTrue(d.discovered().isEmpty());
  }
}
