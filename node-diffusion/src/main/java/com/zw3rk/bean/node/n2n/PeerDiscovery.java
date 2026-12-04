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
package com.zw3rk.bean.node.n2n;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.PeerThreadFailures;
import com.zw3rk.bean.network.protocols.handshake.Handshake;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.peerselection.PublicAddressFilter;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import com.zw3rk.bean.network.protocols.peersharing.PeerSharingClient;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * PeerSharing discovery for N2N clients, expressed only in neutral {@link PeerEndpoint}s.
 *
 * <p>Bootstrap seeds remain first and bypass public-address filtering because they are explicit
 * operator roots. Every peer-shared address is filtered before it reaches this policy.
 */
public final class PeerDiscovery {

  private static final System.Logger LOG = System.getLogger(PeerDiscovery.class.getName());
  private static final int SEED_TIMEOUT_MILLIS = 15_000;
  private static final int TRANSITIVE_BATCH = 64;
  private static final Query WIRE_QUERY = PeerDiscovery::discoverFrom;
  static final Set<Integer> ALLOWED_PROTOCOLS =
      Set.of(MiniProtocolId.HANDSHAKE.number(), MiniProtocolId.PEER_SHARING.number());

  private PeerDiscovery() {}

  /**
   * Ask each seed for peers and return the insertion-ordered, de-duplicated union with seeds first.
   */
  public static List<PeerEndpoint> discover(
      List<PeerEndpoint> seeds, long networkMagic, int perSeed) {
    return discover(seeds, networkMagic, perSeed, WIRE_QUERY);
  }

  static List<PeerEndpoint> discover(
      List<PeerEndpoint> seeds, long networkMagic, int perSeed, Query query) {
    Set<PeerEndpoint> found = new LinkedHashSet<>(seeds);
    int amount = clampAmount(perSeed);
    for (PeerEndpoint seed : seeds) {
      if (Thread.currentThread().isInterrupted()) {
        break;
      }
      try {
        found.addAll(query.request(seed, networkMagic, amount, SEED_TIMEOUT_MILLIS));
      } catch (RuntimeException skipped) {
        LOG.log(
            System.Logger.Level.WARNING, "[discovery] " + seed + " skipped: " + skipped.getMessage());
      }
    }
    return List.copyOf(found);
  }

  /**
   * Breadth-first transitive discovery. Seeds are queried sequentially; each subsequent frontier
   * batch is queried concurrently on virtual threads. The result is deterministic by frontier
   * order, de-duplicated, seeds-first, and never grows beyond {@code targetSize} unless the seed
   * list itself is already larger.
   */
  public static List<PeerEndpoint> discoverTransitive(
      List<PeerEndpoint> seeds, long networkMagic, int perPeer, int targetSize, int timeoutMillis) {
    return discoverTransitive(seeds, networkMagic, perPeer, targetSize, timeoutMillis, WIRE_QUERY);
  }

  static List<PeerEndpoint> discoverTransitive(
      List<PeerEndpoint> seeds,
      long networkMagic,
      int perPeer,
      int targetSize,
      int timeoutMillis,
      Query query) {
    if (targetSize < 0) {
      throw new IllegalArgumentException("targetSize must be non-negative: " + targetSize);
    }
    if (timeoutMillis <= 0) {
      throw new IllegalArgumentException("timeoutMillis must be positive: " + timeoutMillis);
    }
    int limit = Math.max(targetSize, new LinkedHashSet<>(seeds).size());
    int amount = clampAmount(perPeer);
    LinkedHashSet<PeerEndpoint> pool = new LinkedHashSet<>(seeds);
    LinkedHashSet<PeerEndpoint> queried = new LinkedHashSet<>();
    ArrayList<PeerEndpoint> frontier = new ArrayList<>();

    for (PeerEndpoint seed : seeds) {
      if (pool.size() >= limit || Thread.currentThread().isInterrupted()) {
        return List.copyOf(pool);
      }
      queried.add(seed);
      try {
        addBounded(
            query.request(seed, networkMagic, amount, SEED_TIMEOUT_MILLIS), pool, frontier, limit);
      } catch (RuntimeException ignored) {
        // An unreachable bootstrap is not fatal; try the remaining explicit roots.
      }
    }

    int cursor = 0;
    while (pool.size() < limit && cursor < frontier.size()) {
      List<PeerEndpoint> batch = new ArrayList<>(TRANSITIVE_BATCH);
      while (batch.size() < TRANSITIVE_BATCH && cursor < frontier.size()) {
        PeerEndpoint next = frontier.get(cursor++);
        if (queried.add(next)) {
          batch.add(next);
        }
      }
      if (batch.isEmpty()) {
        continue;
      }

      AtomicReferenceArray<List<PeerEndpoint>> replies = new AtomicReferenceArray<>(batch.size());
      List<Thread> probes = new ArrayList<>(batch.size());
      for (int i = 0; i < batch.size(); i++) {
        int index = i;
        PeerEndpoint peer = batch.get(i);
        probes.add(
            Thread.ofVirtual()
                .name("peer-discovery-" + peer)
                // WS78: a per-peer probe; the query owns (and closes) its connection, so an Error
                // is counted and logged, and this peer simply gives no reply.
                .uncaughtExceptionHandler(
                    PeerThreadFailures.endsConnection(
                        "peer-discovery-probe", String.valueOf(peer), () -> {}))
                .start(
                    () -> {
                      try {
                        List<PeerEndpoint> reply =
                            query.request(peer, networkMagic, amount, timeoutMillis);
                        replies.set(index, reply == null ? List.of() : List.copyOf(reply));
                      } catch (RuntimeException ignored) {
                        replies.set(index, List.of());
                      }
                    }));
      }

      for (Thread probe : probes) {
        try {
          probe.join();
        } catch (InterruptedException interrupted) {
          probes.forEach(Thread::interrupt);
          Thread.currentThread().interrupt();
          return List.copyOf(pool);
        }
      }
      for (int i = 0; i < batch.size() && pool.size() < limit; i++) {
        List<PeerEndpoint> reply = replies.get(i);
        if (reply != null) {
          addBounded(reply, pool, frontier, limit);
        }
      }
    }
    return List.copyOf(pool);
  }

  /** Nanoseconds left until {@code deadlineNanos}, at least 1 (0 would mean "wait forever"). */
  private static long remainingNanos(long deadlineNanos) {
    return Math.max(1L, deadlineNanos - System.nanoTime());
  }

  /** Discover from one endpoint with the standard 15-second connect timeout. */
  public static List<PeerEndpoint> discoverFrom(PeerEndpoint seed, long networkMagic, int amount) {
    return discoverFrom(seed, networkMagic, amount, SEED_TIMEOUT_MILLIS);
  }

  /** Discover from one endpoint with an explicit positive connect timeout. */
  public static List<PeerEndpoint> discoverFrom(
      PeerEndpoint seed, long networkMagic, int amount, int timeoutMillis) {
    if (timeoutMillis <= 0) {
      throw new IllegalArgumentException("timeoutMillis must be positive: " + timeoutMillis);
    }
    try (Mux mux =
        Mux.connectTcp(
            seed.host(),
            seed.port(),
            timeoutMillis,
            Mux.DEFAULT_READ_TIMEOUT_MILLIS,
            ALLOWED_PROTOCOLS)) {
      // ZD223: the caller's timeout bounds the whole exchange, not just the TCP connect — a peer
      // that accepts and then stays silent must not cost the 60 s handshake / peer-sharing
      // defaults. Each reply waits only for what is left of one timeout budget.
      long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
      HandshakeResult handshake =
          HandshakeClient.negotiate(
              mux.channel(MiniProtocolId.HANDSHAKE),
              networkMagic,
              Handshake.MIN_VERSION,
              HandshakeClient.maxNegotiableVersion(),
              true,
              1,
              remainingNanos(deadlineNanos));
      if (!(handshake instanceof HandshakeResult.Accepted accepted)
          || accepted.data().peerSharing() == 0) {
        return List.of();
      }
      PeerSharingClient client =
          new PeerSharingClient(
              mux.channel(MiniProtocolId.PEER_SHARING),
              Duration.ofNanos(remainingNanos(deadlineNanos)));
      List<PeerAddress> addresses = client.requestPeers(clampAmount(amount));
      client.done();
      List<PeerEndpoint> endpoints = new ArrayList<>(addresses.size());
      for (PeerAddress address : addresses) {
        PeerEndpoint endpoint = toEndpoint(address);
        if (endpoint != null) {
          endpoints.add(endpoint);
        }
      }
      return List.copyOf(endpoints);
    }
  }

  static PeerEndpoint toEndpoint(PeerAddress address) {
    if (!PublicAddressFilter.isDialablePeer(address)) {
      return null;
    }
    try {
      return switch (address) {
        case PeerAddress.Ipv4 ipv4 ->
            new PeerEndpoint(
                InetAddress.getByAddress(ipv4.addressBytes()).getHostAddress(), ipv4.port());
        case PeerAddress.Ipv6 ipv6 ->
            new PeerEndpoint(
                InetAddress.getByAddress(ipv6.addressBytes()).getHostAddress(), ipv6.port());
      };
    } catch (UnknownHostException | IllegalArgumentException malformed) {
      return null;
    }
  }

  private static int clampAmount(int amount) {
    return Math.max(0, Math.min(amount, 255));
  }

  private static void addBounded(
      List<PeerEndpoint> candidates,
      LinkedHashSet<PeerEndpoint> pool,
      List<PeerEndpoint> frontier,
      int limit) {
    if (candidates == null) {
      return;
    }
    for (PeerEndpoint candidate : candidates) {
      if (pool.size() >= limit) {
        return;
      }
      if (candidate != null && pool.add(candidate)) {
        frontier.add(candidate);
      }
    }
  }

  @FunctionalInterface
  interface Query {
    List<PeerEndpoint> request(PeerEndpoint peer, long networkMagic, int amount, int timeoutMillis);
  }
}
