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

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Relay;
import com.zw3rk.bean.network.protocols.peerselection.LedgerPeers.PoolRelays;
import com.zw3rk.bean.network.protocols.peerselection.Rational;
import com.zw3rk.bean.network.protocols.peerselection.RelayAccessPoint;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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

    Credential acct = Credential.keyHash(new byte[28]);
    // pool 1 has two relays; pool 2 has none (→ dropped).
    PoolParameters params1 =
        new PoolParameters(
            0L,
            340_000_000L,
            Ratio.of(0, 1),
            acct,
            List.of(),
            List.of(new Relay.Address(new byte[] {1, 2, 3, 4}, 3001), new Relay.Srv("x.io")));
    PoolParameters params2 =
        new PoolParameters(0L, 0L, Ratio.of(0, 1), acct, List.of()); // no relays

    HexFormat hex = HexFormat.of();
    Map<String, PoolParameters> byId =
        Map.of(hex.formatHex(poolId(1)), params1, hex.formatHex(poolId(2)), params2);

    List<PoolRelays> out =
        LedgerPeerSource.poolRelays(dist, id -> Optional.ofNullable(byId.get(id)));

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
  void mapsHostRelayToDomain() {
    PoolDistribution.PoolStake p =
        new PoolDistribution.PoolStake(poolId(1), new byte[32], 1, 1, 1L);
    PoolDistribution dist = new PoolDistribution(List.of(p), 1L);
    PoolParameters params =
        new PoolParameters(
            0L,
            0L,
            Ratio.of(0, 1),
            Credential.keyHash(new byte[28]),
            List.of(),
            List.of(new Relay.Host("relay.example.com", 3001)));

    List<PoolRelays> out = LedgerPeerSource.poolRelays(dist, id -> Optional.of(params));

    assertEquals(
        List.of(new RelayAccessPoint.Domain("relay.example.com", 3001)), out.get(0).relays());
  }
}
