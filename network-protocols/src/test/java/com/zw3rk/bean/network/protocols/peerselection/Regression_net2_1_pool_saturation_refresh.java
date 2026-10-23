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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * NET2-1: a saturated discovery pool must keep refreshing instead of halting forever.
 *
 * <p>Before the fix {@code discoverOnce} returned {@code 0} immediately once {@code
 * discovered.size() >= maxPool}, and the only removal path ({@code recordFailure}) had no
 * production caller — so a pool full of dead addresses never discovered another peer. The fix drops
 * already-known/self entries first and then evicts the oldest pooled entry per novel admission.
 *
 * <p>Negative (adversarial): a full pool of stale peers plus an offer of novel peers must admit the
 * newcomers (fails pre-fix with {@code 0} admitted). Positive (control): the pool stays bounded at
 * {@code maxPool} and the exclusion policy (known / self / non-public / cooling-off) still holds
 * while evicting.
 */
final class Regression_net2_1_pool_saturation_refresh {

  /** A routable public test peer (8.8.8.n) — discovery only admits public addresses (PS-1). */
  private static PeerAddress publicPeer(int n) {
    return new PeerAddress.Ipv4(0x08080800L + n, 3001);
  }

  /** An RFC1918 private test peer (10.x) — an established asker, never itself admissible. */
  private static PeerAddress privatePeer(int n) {
    return new PeerAddress.Ipv4(0x0A000000L + n, 3001);
  }

  private static Set<PeerAddress> set(PeerAddress... ps) {
    return new LinkedHashSet<>(List.of(ps));
  }

  /** A querier serving one scripted reply per round (last round repeats). */
  private static final class RoundQuerier implements PeerSharingDiscovery.PeerSharingQuerier {
    final List<List<PeerAddress>> rounds;
    final AtomicInteger asked = new AtomicInteger();

    RoundQuerier(List<List<PeerAddress>> rounds) {
      this.rounds = rounds;
    }

    @Override
    public List<PeerAddress> requestPeers(PeerAddress from, int amount) {
      int i = Math.min(asked.getAndIncrement(), rounds.size() - 1);
      List<PeerAddress> reply = rounds.get(i);
      return reply.size() > amount ? List.copyOf(reply.subList(0, amount)) : reply;
    }
  }

  private static PeerSharingDiscovery discovery(
      RoundQuerier q, java.util.function.Supplier<Set<PeerAddress>> known, int maxPool) {
    return PeerSharingDiscovery.builder(q)
        .established(() -> set(privatePeer(10)))
        .known(known)
        .self(Set.of())
        .maxPool(maxPool)
        .build();
  }

  @Test
  void saturatedPoolAdmitsNovelPeersByEvictingOldest() {
    RoundQuerier q =
        new RoundQuerier(
            List.of(
                List.of(publicPeer(1), publicPeer(2)), // round 1: fills the pool (maxPool 2)
                List.of(publicPeer(3), publicPeer(4)))); // round 2: novel peers
    PeerSharingDiscovery d = discovery(q, Set::of, 2);

    assertEquals(2, d.discoverOnce(10), "first round fills the pool");
    assertEquals(2, d.discovered().size());

    int admitted = d.discoverOnce(10);

    assertTrue(admitted >= 1, "a saturated pool still admits novel peers, got " + admitted);
    assertTrue(
        d.discovered().contains(publicPeer(3)) || d.discovered().contains(publicPeer(4)),
        "the novel peer is pooled: " + d.discovered());
    assertTrue(
        d.discovered().size() <= 2, "the pool never exceeds maxPool, got " + d.discovered().size());
  }

  @Test
  void alreadyKnownEntriesArePurgedToReopenThePool() {
    RoundQuerier q =
        new RoundQuerier(
            List.of(List.of(publicPeer(1), publicPeer(2)), List.of(publicPeer(3), publicPeer(4))));
    Set<PeerAddress> known = new LinkedHashSet<>();
    PeerSharingDiscovery d = discovery(q, () -> Set.copyOf(known), 2);

    d.discoverOnce(10);
    assertEquals(2, d.discovered().size());

    // publicPeer(1) has since joined the dialed set — its pool slot must be reclaimed.
    known.add(publicPeer(1));

    int admitted = d.discoverOnce(10);

    assertFalse(
        d.discovered().contains(publicPeer(1)),
        "the now-known entry leaves the pool: " + d.discovered());
    assertTrue(admitted >= 1, "discovery resumes once stale entries are purged, got " + admitted);
  }

  @Test
  void poolStaysBoundedAndExclusionsHoldWhileEvicting() {
    PeerAddress self = publicPeer(7);
    RoundQuerier q =
        new RoundQuerier(
            List.of(
                List.of(publicPeer(1), publicPeer(2)),
                // A hostile share mixing every excluded class with one genuine newcomer.
                List.of(
                    publicPeer(1), // already known (excluded)
                    self, // our own address
                    privatePeer(20), // non-public steer
                    publicPeer(9), // cooling off after a failed dial
                    publicPeer(3)), // the one genuine newcomer
                List.of(publicPeer(4), publicPeer(5))));
    PeerSharingDiscovery d =
        PeerSharingDiscovery.builder(q)
            .established(() -> set(privatePeer(10)))
            .known(() -> set(publicPeer(1)))
            .self(Set.of(self))
            .maxPool(2)
            .build();
    d.recordFailure(publicPeer(9)); // hold the failed dial out of re-discovery

    // Round 1: publicPeer(1) is already known, so only publicPeer(2) joins.
    d.discoverOnce(10);
    assertFalse(d.discovered().contains(publicPeer(1)), "already-known peers never join");
    assertTrue(d.discovered().contains(publicPeer(2)));

    d.discoverOnce(10);
    Set<PeerAddress> midPool = d.discovered();
    d.discoverOnce(10);

    assertTrue(
        d.discovered().size() <= 2, "the pool never exceeds maxPool, got " + d.discovered().size());
    assertFalse(d.discovered().contains(self), "our own address is excluded while evicting");
    assertFalse(d.discovered().contains(privatePeer(20)), "non-public addresses stay excluded");
    assertFalse(d.discovered().contains(publicPeer(9)), "cooling-off peers stay excluded");
    assertTrue(
        d.discovered().contains(publicPeer(3))
            || d.discovered().contains(publicPeer(4))
            || d.discovered().contains(publicPeer(5)),
        "genuine newcomers are still admitted: " + midPool + " -> " + d.discovered());
  }
}
