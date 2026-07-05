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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.peerselection.LedgerPeers.LedgerPeersKind;
import com.zw3rk.bean.network.protocols.peerselection.LedgerPeers.PoolRelays;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.Test;

/**
 * The #110 upstream-diversity FLOOR on {@link LedgerPeerDiscovery#discover(RandomGenerator, List,
 * int, LedgerPeersKind, DnsResolver, int)}. On a from-genesis Dijkstra net the σ fold under-credits
 * SPO stake, so {@code sqrt(σ)} weighting draws {@code count} copies of the one pool that carries
 * the stake and the resolved set collapses to a SINGLE upstream — the leios single-hub
 * degeneration. The floor tops the set up to {@code minDistinct} distinct upstreams from the
 * stake-independent enumeration; {@code minDistinct == 0} must leave the sample byte-identical.
 */
final class LedgerPeerDiscoveryFloorTest {

  private static final long SEED = 0xBEA110L;

  private static RandomGenerator rng() {
    return new Random(SEED); // fresh each call → identical RNG state for byte-exact comparisons
  }

  private static RelayAccessPoint relay(String name) {
    return new RelayAccessPoint.Domain(name, 3001);
  }

  private static PoolRelays pool(long stakeNum, long stakeDen, String relayName) {
    return new PoolRelays(Rational.of(stakeNum, stakeDen), List.of(relay(relayName)));
  }

  // One σ=1 pool + three σ=0 pools: the sqrt-weighted sample can only draw a single upstream (the
  // σ=0 pools have zero draw probability), yet FOUR distinct relays are registered on-chain.
  private static List<PoolRelays> oneHotThreeCold() {
    return List.of(pool(1, 1, "r1"), pool(0, 1, "r2"), pool(0, 1, "r3"), pool(0, 1, "r4"));
  }

  // A resolver mapping each relay domain to its own distinct public IPv4 (r{N} -> N.0.0.N:3001).
  private static PeerAddress addrOf(String name) {
    int n = Integer.parseInt(name.substring(1)); // "r3" -> 3
    return new PeerAddress.Ipv4(((long) n << 24) | n, 3001); // N.0.0.N
  }

  private static final DnsResolver RESOLVER =
      relay -> relay instanceof RelayAccessPoint.Domain d ? List.of(addrOf(d.name())) : List.of();

  // A resolver where r3 is unresolvable — proves the floor is fail-soft (skips it, still reaches
  // N).
  private static final DnsResolver RESOLVER_R3_DEAD =
      relay ->
          relay instanceof RelayAccessPoint.Domain d && !d.name().equals("r3")
              ? List.of(addrOf(d.name()))
              : List.of();

  @Test
  void stakeWeightedSampleCollapsesToOneUpstreamWithoutTheFloor() {
    // The bug the floor fixes: under σ under-credit the sample resolves exactly ONE distinct peer.
    Set<PeerAddress> noFloor =
        LedgerPeerDiscovery.discover(rng(), oneHotThreeCold(), 8, LedgerPeersKind.ALL, RESOLVER);
    assertEquals(
        1, noFloor.size(), "sqrt(σ) sample collapses to a single upstream, was " + noFloor);
  }

  @Test
  void floorRaisesTheSetToAtLeastMinDistinct() {
    Set<PeerAddress> noFloor =
        LedgerPeerDiscovery.discover(rng(), oneHotThreeCold(), 8, LedgerPeersKind.ALL, RESOLVER);
    Set<PeerAddress> floored =
        LedgerPeerDiscovery.discover(rng(), oneHotThreeCold(), 8, LedgerPeersKind.ALL, RESOLVER, 3);
    assertTrue(floored.size() >= 3, "floor guarantees ≥3 distinct upstreams, was " + floored);
    assertTrue(
        floored.containsAll(noFloor), "the stake-weighted pick is retained (floor only backfills)");
  }

  @Test
  void minDistinctZeroIsByteIdenticalToThePlainSample() {
    Set<PeerAddress> plain =
        LedgerPeerDiscovery.discover(rng(), oneHotThreeCold(), 8, LedgerPeersKind.ALL, RESOLVER);
    Set<PeerAddress> floorOff =
        LedgerPeerDiscovery.discover(rng(), oneHotThreeCold(), 8, LedgerPeersKind.ALL, RESOLVER, 0);
    assertEquals(
        plain, floorOff, "minDistinct=0 must not change the result (preview/preprod path)");
  }

  @Test
  void floorAlreadyMetLeavesTheSampleUntouched() {
    // The sample already has 1 distinct; a floor of 1 must not add anything (no top-up work).
    Set<PeerAddress> plain =
        LedgerPeerDiscovery.discover(rng(), oneHotThreeCold(), 8, LedgerPeersKind.ALL, RESOLVER);
    Set<PeerAddress> met =
        LedgerPeerDiscovery.discover(rng(), oneHotThreeCold(), 8, LedgerPeersKind.ALL, RESOLVER, 1);
    assertEquals(plain, met, "floor already satisfied → identical to the plain sample");
  }

  @Test
  void floorCapsAtTheAvailableDistinctRelays() {
    // minDistinct beyond the registered relays returns all four — bounded, never throws.
    Set<PeerAddress> floored =
        LedgerPeerDiscovery.discover(
            rng(), oneHotThreeCold(), 8, LedgerPeersKind.ALL, RESOLVER, 99);
    assertEquals(4, floored.size(), "only four relays exist; the floor stops at the available set");
  }

  @Test
  void floorIsFailSoftWhenAFloorRelayDoesNotResolve() {
    // r3 is unresolvable; the floor skips it and still reaches ≥3 from r1/r2/r4.
    Set<PeerAddress> floored =
        LedgerPeerDiscovery.discover(
            rng(), oneHotThreeCold(), 8, LedgerPeersKind.ALL, RESOLVER_R3_DEAD, 3);
    assertTrue(floored.size() >= 3, "unresolvable floor relay skipped, still ≥3; was " + floored);
    assertTrue(
        floored.stream().noneMatch(a -> a.equals(addrOf("r3"))), "the dead relay contributes none");
  }

  @Test
  void emptyPoolsWithAFloorYieldEmpty() {
    assertTrue(
        LedgerPeerDiscovery.discover(rng(), List.of(), 8, LedgerPeersKind.ALL, RESOLVER, 5)
            .isEmpty(),
        "no pools → nothing to discover, floor or not");
  }
}
