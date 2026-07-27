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
package com.zw3rk.bean.network.protocols.api;

import com.zw3rk.bean.network.protocols.peerselection.MutablePeerMetrics;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Owner-neutral peer-delivery observations and immutable quality snapshots.
 *
 * <p>The mutable metric maps remain private inside zw3rk's network implementation. Consumers submit
 * immutable delivery facts and can inspect copied scores, but cannot borrow or mutate the
 * governor's metric state.
 */
public final class PeerDeliveryObserver {
  private final MutablePeerMetrics metrics = new MutablePeerMetrics();

  /** Record that a peer delivered a fresh tip/block and optionally fetched adopted blocks. */
  public void observe(Delivery delivery) {
    Objects.requireNonNull(delivery, "delivery");
    var peer = toInternal(delivery.peer());
    metrics.markServed(peer);
    metrics.markFetched(peer, delivery.fetchedBlocks());
  }

  /** Current quality score (higher is healthier). */
  public double quality(Peer peer) {
    return metrics.quality(toInternal(peer));
  }

  /** Immutable quality snapshot for exactly the requested peers. */
  public Map<Peer, Double> snapshot(Set<Peer> peers) {
    Objects.requireNonNull(peers, "peers");
    Map<Peer, Double> snapshot = new LinkedHashMap<>();
    for (Peer peer : peers) {
      snapshot.put(peer, quality(peer));
    }
    return Map.copyOf(snapshot);
  }

  MutablePeerMetrics internalMetrics() {
    return metrics;
  }

  static com.zw3rk.bean.network.protocols.peersharing.PeerAddress toInternal(Peer peer) {
    Objects.requireNonNull(peer, "peer");
    try {
      return com.zw3rk.bean.network.protocols.peersharing.PeerAddress.of(
          InetAddress.getByAddress(peer.address()), peer.port());
    } catch (UnknownHostException impossible) {
      throw new IllegalArgumentException("peer address must be 4 or 16 bytes", impossible);
    }
  }

  static Peer fromInternal(com.zw3rk.bean.network.protocols.peersharing.PeerAddress peer) {
    return new Peer(peer.addressBytes(), peer.port());
  }

  /** A resolved IPv4/IPv6 peer. Address bytes are copied on ingress and access. */
  public record Peer(byte[] address, int port) {
    public Peer {
      Objects.requireNonNull(address, "address");
      if (address.length != 4 && address.length != 16) {
        throw new IllegalArgumentException("peer address must contain 4 or 16 bytes");
      }
      if (port < 1 || port > 65_535) {
        throw new IllegalArgumentException("peer port must be in [1,65535]");
      }
      address = address.clone();
    }

    public static Peer of(InetAddress address, int port) {
      return new Peer(Objects.requireNonNull(address, "address").getAddress(), port);
    }

    /** Return a copy; callers never borrow the observer's backing bytes. */
    @Override
    public byte[] address() {
      return address.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Peer peer
          && port == peer.port
          && Arrays.equals(address, peer.address);
    }

    @Override
    public int hashCode() {
      return 31 * Integer.hashCode(port) + Arrays.hashCode(address);
    }
  }

  /** One immutable delivery observation. */
  public record Delivery(Peer peer, int fetchedBlocks, Instant at) {
    public Delivery {
      Objects.requireNonNull(peer, "peer");
      Objects.requireNonNull(at, "at");
      if (fetchedBlocks < 0) {
        throw new IllegalArgumentException("fetchedBlocks must be non-negative");
      }
    }
  }
}
