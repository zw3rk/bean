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
import com.zw3rk.bean.network.protocols.peerselection.DnsResolver;
import com.zw3rk.bean.network.protocols.peerselection.LedgerPeerDiscovery;
import com.zw3rk.bean.network.protocols.peerselection.LedgerPeers.LedgerPeersKind;
import com.zw3rk.bean.network.protocols.peerselection.LedgerPeers.PoolRelays;
import com.zw3rk.bean.network.protocols.peerselection.PublicAddressFilter;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.net.InetSocketAddress;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.random.RandomGenerator;

/**
 * Produces the <b>governor-driven peer set</b> the node follows — a stake-weighted,
 * eclipse-resistant mix instead of a static relay list. It combines the configured root peers
 * (always kept) with ledger peers: the registered pools' relays ({@link LedgerPeerSource}),
 * stake-weighted-sampled and DNS-resolved ({@link LedgerPeerDiscovery}) to {@code host:port}
 * strings the multi-peer follow dials. This wires the P2P peer selection into the node without
 * replacing the follow machinery: the governor <em>selects</em>, the existing follower
 * <em>connects</em>.
 *
 * <p>This is the initial-selection form. Live churn (continuously rotating the followed set via the
 * {@code PeerSelectionLoop}) needs the follower to accept a dynamic peer supplier — a documented
 * follow-up. Today the snapshot pools carry no relays (only re-registered/new pools do), so the
 * ledger contribution grows as the node follows; the root peers guarantee a working set meanwhile.
 */
public final class GovernorPeerProvider {

  private GovernorPeerProvider() {}

  /** Governor-curated peers from the live ledger state (current-epoch stake-weighted pools). */
  public static List<String> peers(
      List<String> rootPeers,
      LedgerState ledgerState,
      DnsResolver resolver,
      int targetCount,
      RandomGenerator rng) {
    return peers(rootPeers, ledgerState, resolver, targetCount, rng, java.util.Set.of());
  }

  /**
   * As above, excluding our own pools' relays ({@code excludePoolIdsHex}) from the ledger sample,
   * so a producing node never dials its own registered relay (which loops back through the inbound
   * tunnel as a useless self-connection — see {@link LedgerPeerSource#poolRelays(LedgerState,
   * java.util.Set)}).
   */
  public static List<String> peers(
      List<String> rootPeers,
      LedgerState ledgerState,
      DnsResolver resolver,
      int targetCount,
      RandomGenerator rng,
      java.util.Set<String> excludePoolIdsHex) {
    return peers(
        rootPeers,
        LedgerPeerSource.poolRelays(ledgerState, excludePoolIdsHex),
        resolver,
        targetCount,
        rng);
  }

  /**
   * The testable core: root peers (kept, first) plus stake-weighted ledger peers sampled from
   * {@code ledgerPools} and resolved, deduplicated and capped at {@code targetCount}.
   */
  public static List<String> peers(
      List<String> rootPeers,
      List<PoolRelays> ledgerPools,
      DnsResolver resolver,
      int targetCount,
      RandomGenerator rng) {
    Set<String> out = new LinkedHashSet<>(rootPeers); // roots always included, first
    int want = targetCount - out.size();
    if (want > 0 && !ledgerPools.isEmpty()) {
      // Oversample (draws repeat across pools and some relays won't resolve), then take to target.
      Set<PeerAddress> sampled =
          LedgerPeerDiscovery.discover(rng, ledgerPools, want * 2, LedgerPeersKind.ALL, resolver);
      for (PeerAddress p : sampled) {
        if (out.size() >= targetCount) {
          break;
        }
        // PS-1: a ledger-discovered relay is untrusted (anyone can register a pool advertising a
        // relay that points at a victim or our own loopback) — admit only routable public ones.
        // Roots above are operator-configured and intentionally not filtered (devnet / tunnel).
        if (PublicAddressFilter.isPublic(p)) {
          out.add(hostPort(p));
        }
      }
    }
    return List.copyOf(out);
  }

  /** A {@link PeerAddress} as the {@code host:port} the follow's {@code tcpFactory} parses. */
  static String hostPort(PeerAddress peer) {
    InetSocketAddress sa = peer.socketAddress();
    return sa.getHostString() + ":" + sa.getPort();
  }
}
