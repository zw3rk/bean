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
import com.zw3rk.bean.network.protocols.peerselection.PublicAddressFilter;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import com.zw3rk.bean.network.protocols.peersharing.PeerSharingClient;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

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

  /**
   * <b>Transitive</b> discovery: BFS the peer graph — ask the seeds, then the peers they share,
   * then <em>their</em> peers — until the pool reaches {@code targetSize} (or the frontier is
   * exhausted). Each round probes a batch of unqueried peers <b>in parallel</b> (virtual threads,
   * short timeout) since most are firewalled and must fail fast; the connectable fraction grows the
   * pool. This is how a few seeds become the hundreds of relays a high-fan-out parallel sync needs.
   */
  public static List<FromGenesisSync.Peer> discoverTransitive(
      List<FromGenesisSync.Peer> seeds,
      long networkMagic,
      int perPeer,
      int targetSize,
      int timeoutMs) {
    Set<FromGenesisSync.Peer> pool = ConcurrentHashMap.newKeySet();
    Set<FromGenesisSync.Peer> queried = ConcurrentHashMap.newKeySet();
    pool.addAll(seeds);
    ConcurrentLinkedQueue<FromGenesisSync.Peer> frontier = new ConcurrentLinkedQueue<>();
    // Round 0 — probe the few seeds SEQUENTIALLY (a generous timeout): the backbones rate-limit
    // simultaneous connects from one IP, so don't fan out on them. Their shared peers seed the
    // frontier that the parallel rounds below then expand.
    for (FromGenesisSync.Peer seed : seeds) {
      queried.add(seed);
      try {
        for (FromGenesisSync.Peer f : discoverFrom(seed, networkMagic, perPeer, 15_000)) {
          if (pool.add(f)) {
            frontier.add(f);
          }
        }
      } catch (RuntimeException ignored) {
        // seed unreachable — skip
      }
    }
    while (pool.size() < targetSize && !frontier.isEmpty()) {
      // Take a batch of not-yet-queried peers for this round.
      List<FromGenesisSync.Peer> batch = new ArrayList<>();
      FromGenesisSync.Peer p;
      while (batch.size() < 64 && (p = frontier.poll()) != null) {
        if (queried.add(p)) {
          batch.add(p);
        }
      }
      if (batch.isEmpty()) {
        continue;
      }
      ConcurrentLinkedQueue<FromGenesisSync.Peer> found = new ConcurrentLinkedQueue<>();
      List<Thread> probes = new ArrayList<>(batch.size());
      for (FromGenesisSync.Peer seed : batch) {
        probes.add(
            Thread.ofVirtual()
                .start(
                    () -> {
                      try {
                        found.addAll(discoverFrom(seed, networkMagic, perPeer, timeoutMs));
                      } catch (RuntimeException ignored) {
                        // firewalled / refused — skip
                      }
                    }));
      }
      for (Thread t : probes) {
        try {
          t.join();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return new ArrayList<>(pool);
        }
      }
      for (FromGenesisSync.Peer f : found) {
        if (pool.add(f) && pool.size() < targetSize) {
          frontier.add(f); // a newly-seen peer — query it next for more
        }
      }
    }
    return new ArrayList<>(pool);
  }

  /** Discover from a single seed (handshake with peer-sharing, then one requestPeers). */
  public static List<FromGenesisSync.Peer> discoverFrom(
      FromGenesisSync.Peer seed, long networkMagic, int amount) {
    return discoverFrom(seed, networkMagic, amount, 15_000);
  }

  /** As above, with an explicit connect timeout (short, for parallel transitive probing). */
  public static List<FromGenesisSync.Peer> discoverFrom(
      FromGenesisSync.Peer seed, long networkMagic, int amount, int timeoutMs) {
    try (Mux mux = Mux.connectTcp(seed.host(), seed.port(), timeoutMs)) {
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

  static FromGenesisSync.Peer toPeer(PeerAddress a) {
    // PS-1: a discovered / peer-shared address is untrusted — admit only routable public ones, so a
    // malicious peer cannot steer the from-genesis fan-out at our own loopback, an internal/RFC1918
    // host (SSRF), a multicast group, or a victim (amplification). Seeds (operator roots) bypass
    // toPeer and are not filtered. (Ported from work/tx-fuzzer-hardening, audit §6.)
    if (!PublicAddressFilter.isPublic(a)) {
      return null;
    }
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
