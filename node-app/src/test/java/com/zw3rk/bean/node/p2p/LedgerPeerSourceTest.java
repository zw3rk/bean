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

import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.Relay;
import com.zw3rk.bean.network.protocols.peerselection.LedgerPeers.PoolRelays;
import com.zw3rk.bean.network.protocols.peerselection.Rational;
import com.zw3rk.bean.network.protocols.peerselection.RelayAccessPoint;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The ledger-peer source adapter: pool distribution + relays → stake-weighted PoolRelays. */
final class LedgerPeerSourceTest {

  private static byte[] poolId(int n) {
    byte[] id = new byte[28];
    id[27] = (byte) n;
    return id;
  }

  @Test
  void mapsStakeAndRelaysDroppingRelaylessPools() {
    PoolDistribution.PoolStake p1 =
        new PoolDistribution.PoolStake(poolId(1), new byte[32], 3, 4, 3_000_000L);
    PoolDistribution.PoolStake p2 =
        new PoolDistribution.PoolStake(poolId(2), new byte[32], 1, 4, 1_000_000L);
    PoolDistribution dist = new PoolDistribution(List.of(p1, p2), 4_000_000L);

    HexFormat hex = HexFormat.of();
    // pool 1 has two relays; pool 2 has none (→ dropped).
    Map<String, List<Relay>> relaysById =
        Map.of(
            hex.formatHex(poolId(1)),
            List.of(new Relay.Address(new byte[] {1, 2, 3, 4}, 3001), new Relay.Srv("x.io")),
            hex.formatHex(poolId(2)),
            List.of());

    List<PoolRelays> out =
        LedgerPeerSource.poolRelays(dist, id -> relaysById.getOrDefault(id, List.of()));

    assertEquals(1, out.size(), "the relay-less pool 2 is dropped");
    assertEquals(Rational.of(3, 4), out.get(0).stake(), "pool 1's exact relative stake");
    assertEquals(
        List.of(
            new RelayAccessPoint.Address(new PeerAddress.Ipv4(0x01020304L, 3001)),
            new RelayAccessPoint.SrvDomain("x.io")),
        out.get(0).relays(),
        "ledger relays mapped to RelayAccessPoints (IPv4 literal + SRV)");
  }

  @Test
  void excludesOurOwnPoolsSoWeNeverDialOurOwnRelay() {
    // Two pools, both with a relay. Pool 1 is "ours" — excluded, so its relay is never sampled
    // (behind the inbound tunnel our own relay loops straight back to us — a useless self-dial).
    PoolDistribution.PoolStake ours =
        new PoolDistribution.PoolStake(poolId(1), new byte[32], 1, 2, 1_000_000L);
    PoolDistribution.PoolStake other =
        new PoolDistribution.PoolStake(poolId(2), new byte[32], 1, 2, 1_000_000L);
    PoolDistribution dist = new PoolDistribution(List.of(ours, other), 2_000_000L);

    HexFormat hex = HexFormat.of();
    Map<String, List<Relay>> relaysById =
        Map.of(
            hex.formatHex(poolId(1)), List.of(new Relay.Host("self.relay", 3001)),
            hex.formatHex(poolId(2)), List.of(new Relay.Host("other.relay", 3001)));

    List<PoolRelays> out =
        LedgerPeerSource.poolRelays(
            dist,
            id -> relaysById.getOrDefault(id, List.of()),
            java.util.Set.of(hex.formatHex(poolId(1))));

    assertEquals(1, out.size(), "our own pool is excluded; only the other pool remains");
    assertEquals(
        List.of(new RelayAccessPoint.Domain("other.relay", 3001)),
        out.get(0).relays(),
        "only the non-self pool's relay is sampled");
  }

  @Test
  void mapsHostRelayToDomain() {
    PoolDistribution.PoolStake p =
        new PoolDistribution.PoolStake(poolId(1), new byte[32], 1, 1, 1L);
    PoolDistribution dist = new PoolDistribution(List.of(p), 1L);
    List<Relay> relays = List.of(new Relay.Host("relay.example.com", 3001));

    List<PoolRelays> out = LedgerPeerSource.poolRelays(dist, id -> relays);

    assertEquals(
        List.of(new RelayAccessPoint.Domain("relay.example.com", 3001)), out.get(0).relays());
  }
}
