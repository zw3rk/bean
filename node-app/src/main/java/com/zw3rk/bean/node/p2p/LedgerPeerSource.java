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

import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.Relay;
import com.zw3rk.bean.network.protocols.peerselection.LedgerPeers.PoolRelays;
import com.zw3rk.bean.network.protocols.peerselection.Rational;
import com.zw3rk.bean.network.protocols.peerselection.RelayAccessPoint;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/**
 * Bridges the ledger's per-pool stake + relays to the P2P sampler's input — the live ledger-peer
 * source. {@code network-protocols} cannot depend on {@code ledger-conway}, so this adapter lives
 * in {@code node-app} (which depends on both) and maps each registered pool to a {@link PoolRelays}
 * = (relative stake, its relays as {@link RelayAccessPoint}s). The P2P loop then
 * stake-weighted-samples these and resolves them to connectable peers ({@code
 * LedgerPeerDiscovery}).
 *
 * <p>Stake comes from {@link PoolDistribution} (exact {@code numerator/denominator}); relays from
 * {@link LedgerState#relaysOf} (the current registered set — seeded from the snapshot's {@code
 * psStakePools} + grown by live registrations). Pools with no modelled relays are dropped (nothing
 * to dial).
 */
public final class LedgerPeerSource {

  private static final HexFormat HEX = HexFormat.of();

  private LedgerPeerSource() {}

  /** The ledger peers for the live state: the current epoch's pool distribution × its relays. */
  public static List<PoolRelays> poolRelays(LedgerState ledgerState) {
    return poolRelays(ledgerState, Set.of());
  }

  /**
   * As above, but <b>excluding</b> pools whose pool-id hex is in {@code excludePoolIdsHex}. Used to
   * drop bean's OWN pools so the node never dials its own registered relay — behind a reverse-SSH
   * tunnel that relay address loops straight back to us, a wasteful self-connection that inflates
   * the inbound surface and never syncs anything (same chain).
   */
  public static List<PoolRelays> poolRelays(
      LedgerState ledgerState, Set<String> excludePoolIdsHex) {
    return ledgerState
        .poolDistributionForEpoch(ledgerState.currentEpoch())
        .map(dist -> poolRelays(dist, ledgerState::relaysOf, excludePoolIdsHex))
        .orElse(List.of());
  }

  /** The testable core, excluding nothing. */
  public static List<PoolRelays> poolRelays(
      PoolDistribution dist, Function<String, List<Relay>> relaysLookup) {
    return poolRelays(dist, relaysLookup, Set.of());
  }

  /**
   * The testable core: map each pool in {@code dist} to {@code (relativeStake, relays)}, looking up
   * its relays via {@code relaysLookup} (keyed by the pool id's hex). Relay-less pools are omitted,
   * as are pools whose id hex is in {@code excludePoolIdsHex} (our own — no self-dialing).
   */
  public static List<PoolRelays> poolRelays(
      PoolDistribution dist,
      Function<String, List<Relay>> relaysLookup,
      Set<String> excludePoolIdsHex) {
    List<PoolRelays> out = new ArrayList<>();
    for (PoolDistribution.PoolStake ps : dist.pools()) {
      String poolIdHex = HEX.formatHex(ps.poolId());
      if (excludePoolIdsHex.contains(poolIdHex)) {
        continue; // our own pool — don't sample our own relay (it loops back through the tunnel)
      }
      List<RelayAccessPoint> relays =
          relaysLookup.apply(poolIdHex).stream().map(LedgerPeerSource::toRelayAccessPoint).toList();
      if (!relays.isEmpty()) {
        out.add(new PoolRelays(Rational.of(ps.stakeNumerator(), ps.stakeDenominator()), relays));
      }
    }
    return out;
  }

  /** Map a ledger {@link Relay} to the peer-selection layer's {@link RelayAccessPoint}. */
  private static RelayAccessPoint toRelayAccessPoint(Relay relay) {
    return switch (relay) {
      case Relay.Address a -> new RelayAccessPoint.Address(peerAddress(a.ip(), a.port()));
      case Relay.Host h -> new RelayAccessPoint.Domain(h.dnsName(), h.port());
      case Relay.Srv s -> new RelayAccessPoint.SrvDomain(s.dnsName());
    };
  }

  /**
   * A literal IP (4 or 16 bytes) + port as a {@link PeerAddress} (no DNS — getByAddress is
   * literal).
   */
  private static PeerAddress peerAddress(byte[] ip, int port) {
    try {
      return PeerAddress.of(InetAddress.getByAddress(ip), port);
    } catch (UnknownHostException e) {
      // getByAddress only rejects a wrong-length array; a decoded relay IP is always 4 or 16 bytes.
      throw new IllegalStateException("relay IP is not 4 or 16 bytes: " + ip.length, e);
    }
  }
}
