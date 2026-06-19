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
package com.zw3rk.bean.node.sync;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import com.zw3rk.bean.network.protocols.peersharing.PeerSharingClient;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Discover relays beyond the bootstrap seeds via the N2N <b>PeerSharing</b> mini-protocol (mux id
 * 10) — so a parallel from-genesis sync can fan BlockFetch across many peers, not just the few
 * fixed backbones (which cap connections per IP and reset under load). For each seed: handshake
 * requesting {@code peerSharing=1}, then {@code requestPeers}; the returned {@link PeerAddress}es
 * become {@link FromGenesisSync.Peer}s.
 */
public final class PeerDiscovery {

  private PeerDiscovery() {}

  /**
   * Ask each seed to share up to {@code perSeed} relays; returns the de-duplicated union (seeds
   * first). A seed that refuses peer sharing or errors is skipped.
   */
  public static List<FromGenesisSync.Peer> discover(
      List<FromGenesisSync.Peer> seeds, long networkMagic, int perSeed) {
    Set<FromGenesisSync.Peer> found = new LinkedHashSet<>(seeds);
    for (FromGenesisSync.Peer seed : seeds) {
      try {
        found.addAll(discoverFrom(seed, networkMagic, perSeed));
      } catch (RuntimeException e) {
        System.err.println("[discovery] " + seed + " skipped: " + e.getMessage());
      }
    }
    return new ArrayList<>(found);
  }

  /** Discover from a single seed (handshake with peer-sharing, then one requestPeers). */
  public static List<FromGenesisSync.Peer> discoverFrom(
      FromGenesisSync.Peer seed, long networkMagic, int amount) {
    try (Mux mux = Mux.connectTcp(seed.host(), seed.port(), 15_000)) {
      HandshakeResult hs =
          HandshakeClient.negotiateWithPeerSharing(
              mux.channel(MiniProtocolId.HANDSHAKE), networkMagic);
      if (!(hs instanceof HandshakeResult.Accepted accepted)) {
        return List.of();
      }
      if (accepted.data().peerSharing() == 0) {
        return List.of(); // peer declined to share
      }
      PeerSharingClient ps = new PeerSharingClient(mux.channel(MiniProtocolId.PEER_SHARING));
      List<PeerAddress> addrs = ps.requestPeers(Math.min(amount, 255));
      ps.done();
      List<FromGenesisSync.Peer> peers = new ArrayList<>(addrs.size());
      for (PeerAddress a : addrs) {
        FromGenesisSync.Peer p = toPeer(a);
        if (p != null) {
          peers.add(p);
        }
      }
      return peers;
    }
  }

  private static FromGenesisSync.Peer toPeer(PeerAddress a) {
    try {
      return switch (a) {
        case PeerAddress.Ipv4 v4 ->
            new FromGenesisSync.Peer(
                InetAddress.getByAddress(v4.addressBytes()).getHostAddress(), v4.port());
        case PeerAddress.Ipv6 v6 ->
            new FromGenesisSync.Peer(
                InetAddress.getByAddress(v6.addressBytes()).getHostAddress(), v6.port());
      };
    } catch (UnknownHostException e) {
      return null; // malformed address length — skip
    }
  }
}
