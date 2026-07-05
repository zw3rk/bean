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
package com.zw3rk.bean.node.p2p;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.peerselection.DnsResolver;
import com.zw3rk.bean.network.protocols.peerselection.LedgerPeers.PoolRelays;
import com.zw3rk.bean.network.protocols.peerselection.Rational;
import com.zw3rk.bean.network.protocols.peerselection.RelayAccessPoint;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** The governor-curated peer list: config roots + stake-weighted, resolved ledger peers. */
final class GovernorPeerProviderTest {

  // A fake resolver: relay domain "relay-a" -> 1.0.0.1, single host so the draw is deterministic.
  private static final DnsResolver RESOLVER =
      relay ->
          relay instanceof RelayAccessPoint.Domain d && d.name().equals("relay-a")
              ? List.of(new PeerAddress.Ipv4(0x01000001L, 3001))
              : List.of();

  private static List<PoolRelays> onePool() {
    return List.of(
        new PoolRelays(Rational.of(1, 1), List.of(new RelayAccessPoint.Domain("relay-a", 3001))));
  }

  @Test
  void keepsRootsFirstAndAppendsResolvedLedgerPeers() {
    List<String> peers =
        GovernorPeerProvider.peers(
            List.of("10.0.0.1:3001"), onePool(), RESOLVER, 5, new Random(42));
    assertEquals("10.0.0.1:3001", peers.get(0), "root peers come first");
    assertTrue(peers.contains("1.0.0.1:3001"), "the resolved ledger relay is included");
    assertEquals(2, peers.size());
  }

  @Test
  void capsLedgerAdditionsAtTarget() {
    // target already met by the root → no ledger peers added.
    List<String> peers =
        GovernorPeerProvider.peers(
            List.of("10.0.0.1:3001"), onePool(), RESOLVER, 1, new Random(42));
    assertEquals(List.of("10.0.0.1:3001"), peers);
  }

  @Test
  void ledgerOnlyWhenNoRoots() {
    List<String> peers =
        GovernorPeerProvider.peers(List.of(), onePool(), RESOLVER, 5, new Random(42));
    assertEquals(List.of("1.0.0.1:3001"), peers);
  }

  @Test
  void deduplicatesAcrossRootsAndLedger() {
    // The root already names the address the ledger relay resolves to → no duplicate.
    List<String> peers =
        GovernorPeerProvider.peers(List.of("1.0.0.1:3001"), onePool(), RESOLVER, 5, new Random(42));
    assertEquals(List.of("1.0.0.1:3001"), peers);
  }

  // ---- big-ledger sampling (governorPeers) -------------------------------------------------

  // A multi-relay resolver: each pool relay resolves to one distinct public IPv4 so draws are
  // pinned to a known host:port; an unknown relay resolves to nothing.
  private static final DnsResolver MULTI =
      relay -> {
        if (relay instanceof RelayAccessPoint.Domain d) {
          return switch (d.name()) {
            case "relay-h" -> List.of(new PeerAddress.Ipv4(0x01000001L, 3001)); // 1.0.0.1
            case "relay-w" -> List.of(new PeerAddress.Ipv4(0x02000002L, 3001)); // 2.0.0.2
            case "relay-l" -> List.of(new PeerAddress.Ipv4(0x03000003L, 3001)); // 3.0.0.3
            default -> List.of();
          };
        }
        return List.of();
      };

  private static PoolRelays pool(long num, long den, String relayName) {
    return new PoolRelays(
        Rational.of(num, den), List.of(new RelayAccessPoint.Domain(relayName, 3001)));
  }

  // One overwhelmingly dominant pool (0.95) → sole big-ledger pool (the 0.05 light pool's
  // predecessor cumulative 0.95 > 0.9 quota, so it is outside the big set) but still sampled by the
  // sqrt-weighted ALL path.
  private static List<PoolRelays> heavyLight() {
    return List.of(pool(95, 100, "relay-h"), pool(5, 100, "relay-l"));
  }

  // Two ~equal dominant pools (0.46/0.46) holding the top 90% → both are big-ledger pools; the 0.08
  // tail pool is excluded from the big set.
  private static List<PoolRelays> twoBig() {
    return List.of(pool(46, 100, "relay-h"), pool(46, 100, "relay-w"), pool(8, 100, "relay-l"));
  }

  @Test
  void bigLedgerPeersAppearInBothAllAndBigLedger() {
    GovernorPeerProvider.GovernorPeers gp =
        GovernorPeerProvider.governorPeers(List.of(), heavyLight(), MULTI, 5, 2, new Random(42));
    assertTrue(gp.bigLedger().contains("1.0.0.1:3001"), "heavy pool relay is a big-ledger peer");
    assertTrue(gp.all().contains("1.0.0.1:3001"), "heavy pool relay also appears in the full set");
  }

  @Test
  void bigLedgerIsSubsetOfAll() {
    GovernorPeerProvider.GovernorPeers gp =
        GovernorPeerProvider.governorPeers(
            List.of("10.0.0.1:3001"), heavyLight(), MULTI, 5, 2, new Random(42));
    assertFalse(gp.bigLedger().isEmpty(), "the big-ledger backbone is non-empty");
    assertTrue(gp.all().containsAll(gp.bigLedger()), "every big-ledger peer is also in `all`");
  }

  @Test
  void rootsComeFirstInAll() {
    GovernorPeerProvider.GovernorPeers gp =
        GovernorPeerProvider.governorPeers(
            List.of("10.0.0.1:3001"), heavyLight(), MULTI, 5, 2, new Random(42));
    assertEquals("10.0.0.1:3001", gp.all().get(0), "the configured root peer is first in `all`");
  }

  @Test
  void bigLedgerPeersSurviveTheTargetCountCap() {
    // targetCount=1 would admit only ONE ledger peer, yet the two reserved big-ledger backbone
    // peers must both survive — the cap never drops a backbone peer, so `all` exceeds targetCount
    // rather than losing one. bigLedgerCount=6 oversamples the two equal pools so both resolve.
    GovernorPeerProvider.GovernorPeers gp =
        GovernorPeerProvider.governorPeers(List.of(), twoBig(), MULTI, 1, 6, new Random(42));
    assertEquals(2, gp.bigLedger().size(), "both big pools resolved to distinct big-ledger peers");
    assertTrue(gp.all().containsAll(gp.bigLedger()), "both backbone peers kept despite the cap");
    assertEquals(2, gp.all().size(), "the targetCount=1 cap did not drop a reserved backbone peer");
  }

  @Test
  void allSetIsStillSqrtSampledWhenBigDisabled() {
    // bigLedgerCount=0 skips big sampling entirely → the RNG is consumed identically to the legacy
    // peers(...) path, so `all` is byte-identical to the established sqrt-weighted output.
    List<PoolRelays> pools = heavyLight();
    List<String> baseline =
        GovernorPeerProvider.peers(List.of("10.0.0.1:3001"), pools, MULTI, 5, new Random(7));
    GovernorPeerProvider.GovernorPeers gp =
        GovernorPeerProvider.governorPeers(
            List.of("10.0.0.1:3001"), pools, MULTI, 5, 0, new Random(7));
    assertEquals(baseline, gp.all(), "ALL/sqrt sampling is preserved when big-ledger is disabled");
  }

  @Test
  void emptyDistributionYieldsEmptyBigLedgerWithoutThrowing() {
    GovernorPeerProvider.GovernorPeers gp =
        GovernorPeerProvider.governorPeers(
            List.of("10.0.0.1:3001"), List.of(), MULTI, 5, 2, new Random(42));
    assertTrue(gp.bigLedger().isEmpty(), "no pools → no big-ledger peers");
    assertEquals(List.of("10.0.0.1:3001"), gp.all(), "only the configured roots remain");
  }

  @Test
  void bigLedgerCountZeroLeavesAllUnchanged() {
    List<PoolRelays> pools = heavyLight();
    List<String> baseline =
        GovernorPeerProvider.peers(List.of("10.0.0.1:3001"), pools, MULTI, 5, new Random(13));
    GovernorPeerProvider.GovernorPeers gp =
        GovernorPeerProvider.governorPeers(
            List.of("10.0.0.1:3001"), pools, MULTI, 5, 0, new Random(13));
    assertTrue(gp.bigLedger().isEmpty(), "bigLedgerCount=0 → empty bigLedger");
    assertEquals(baseline, gp.all(), "`all` matches the big-disabled baseline");
  }

  // ---- #110 upstream-diversity floor -------------------------------------------------------

  // A resolver over the diverse set: each relay → its own distinct public IPv4 (r{N} -> N.0.0.N).
  private static final DnsResolver DIVERSE =
      relay -> {
        if (relay instanceof RelayAccessPoint.Domain d && d.name().startsWith("r")) {
          int n = Integer.parseInt(d.name().substring(1));
          return List.of(new PeerAddress.Ipv4(((long) n << 24) | n, 3001)); // N.0.0.N
        }
        return List.of();
      };

  // One σ=1 pool + three σ=0 pools (the from-genesis Dijkstra under-credit): the sqrt sample can
  // only draw the single stake-bearing pool's slot, so without the floor ONE ledger peer resolves.
  private static List<PoolRelays> oneHotThreeCold() {
    return List.of(pool(1, 1, "r1"), pool(0, 1, "r2"), pool(0, 1, "r3"), pool(0, 1, "r4"));
  }

  @Test
  void diversityFloorRaisesDistinctLedgerPeers() {
    // Without the floor the σ-collapsed sample yields exactly one ledger peer...
    GovernorPeerProvider.GovernorPeers none =
        GovernorPeerProvider.governorPeers(
            List.of(), oneHotThreeCold(), DIVERSE, 5, 0, new Random(1));
    assertEquals(1, none.all().size(), "σ-collapse → a single ledger upstream, was " + none.all());

    // ...with a floor of 3 the all-ledger fill reaches ≥3 distinct upstreams.
    GovernorPeerProvider.GovernorPeers floored =
        GovernorPeerProvider.governorPeers(
            List.of(), oneHotThreeCold(), DIVERSE, 5, 0, new Random(1), 3);
    assertTrue(floored.all().size() >= 3, "floor guarantees ≥3 upstreams, was " + floored.all());
    assertTrue(floored.all().containsAll(none.all()), "the stake-weighted pick is retained");
  }

  @Test
  void diversityFloorZeroIsByteIdenticalToTheDefault() {
    // minDistinct=0 (the preview/preprod default) must reproduce the legacy stake-weighted output.
    List<PoolRelays> pools = oneHotThreeCold();
    GovernorPeerProvider.GovernorPeers legacy =
        GovernorPeerProvider.governorPeers(
            List.of("10.0.0.9:3001"), pools, DIVERSE, 5, 2, new Random(9));
    GovernorPeerProvider.GovernorPeers floorOff =
        GovernorPeerProvider.governorPeers(
            List.of("10.0.0.9:3001"), pools, DIVERSE, 5, 2, new Random(9), 0);
    assertEquals(legacy.all(), floorOff.all(), "minDistinct=0 leaves `all` byte-identical");
    assertEquals(
        legacy.bigLedger(), floorOff.bigLedger(), "minDistinct=0 leaves the backbone alone");
  }

  @Test
  void diversityFloorIsBoundedByTheTargetCount() {
    // The floor can never exceed the targetCount budget (clamped in the core).
    GovernorPeerProvider.GovernorPeers floored =
        GovernorPeerProvider.governorPeers(
            List.of(), oneHotThreeCold(), DIVERSE, 2, 0, new Random(1), 99);
    assertTrue(
        floored.all().size() <= 2, "floor respects the targetCount cap, was " + floored.all());
  }
}
