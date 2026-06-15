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
}
