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
package com.zw3rk.bean.network.protocols.peersharing;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.function.LongSupplier;
import java.util.random.RandomGenerator;

/**
 * HC15: which of the shareable peers one PeerSharing reply carries — upstream's {@code
 * computePeerSharingPeers} (ouroboros-network 1.2.0.0 {@code lib/Ouroboros/Network/PeerSharing.hs:
 * 198-237}). The shareable set is ordered by a salted hash and the first {@code min(maxPeers,
 * amount)} are returned. The salt is drawn afresh once every {@link #STICKY_NANOS} ({@code
 * ps_POLICY_PEER_SHARE_STICKY_TIME = 823} s) and is the same for every requester in between, so a
 * node's answer is stable for a while, changes over time, and differs from another node's answer
 * over the same set. A peer added to or removed from the set moves the answer by at most that one
 * peer. Replies are capped at {@link #MAX_PEERS} ({@code ps_POLICY_PEER_SHARE_MAX_PEERS = 10}).
 *
 * <p>Before this, bean answered every request with the same first {@code n} entries of a fixed
 * order, forever: every requester learned the same few peers and nothing new on a repeat. Upstream
 * does not add the node's own address to the reply (amaru does), and neither does this.
 *
 * <p>Thread-safe: one instance serves every PeerSharing responder of a node.
 */
public final class PeerShareSelection {

  /** {@code ps_POLICY_PEER_SHARE_STICKY_TIME}: how long one salt is used, 823 s. */
  public static final long STICKY_NANOS = 823L * 1_000_000_000L;

  /** {@code ps_POLICY_PEER_SHARE_MAX_PEERS}: the most peers one reply carries. */
  public static final int MAX_PEERS = 10;

  private static final PeerShareSelection SHARED = new PeerShareSelection();

  /** The node-wide selection every responder uses by default (upstream: one per node kernel). */
  public static PeerShareSelection shared() {
    return SHARED;
  }

  private final RandomGenerator random;
  private final LongSupplier nanoClock;
  private final long stickyNanos;
  private long salt;
  private long reSaltAt;
  private boolean salted;

  /** Production: a random salt source and the monotonic clock. */
  public PeerShareSelection() {
    this(RandomGenerator.of("L64X128MixRandom"), System::nanoTime, STICKY_NANOS);
  }

  /** Test seam: an explicit salt source, clock, and salt lifetime. */
  PeerShareSelection(RandomGenerator random, LongSupplier nanoClock, long stickyNanos) {
    this.random = random;
    this.nanoClock = nanoClock;
    this.stickyNanos = stickyNanos;
  }

  /**
   * The peers to share for a request of {@code amount} from the shareable {@code available} set
   * (duplicates are ignored): at most {@code min(amount, MAX_PEERS)}, in salted-hash order.
   */
  public List<PeerAddress> select(Collection<PeerAddress> available, int amount) {
    int take = Math.min(Math.max(0, amount), MAX_PEERS);
    if (take == 0 || available.isEmpty()) {
      return List.of();
    }
    long s = currentSalt();
    List<PeerAddress> peers = new ArrayList<>(new LinkedHashSet<>(available));
    peers.sort(
        Comparator.comparingLong((PeerAddress p) -> saltedHash(s, p))
            .thenComparing(PeerAddress::toString)); // total order on a (2^-64) hash tie
    return List.copyOf(peers.subList(0, Math.min(take, peers.size())));
  }

  /** The salt for now: re-drawn once its sticky time has run out (upstream {@code psReSaltAtVar}). */
  private synchronized long currentSalt() {
    long now = nanoClock.getAsLong();
    if (!salted || now - reSaltAt >= 0) {
      salt = random.nextLong();
      reSaltAt = now + stickyNanos;
      salted = true;
    }
    return salt;
  }

  /** A salted 64-bit hash of {@code peer} (SplitMix64 finaliser over the salt and the address). */
  static long saltedHash(long salt, PeerAddress peer) {
    long h = salt;
    for (byte b : peer.addressBytes()) {
      h = mix(h ^ (b & 0xFFL));
    }
    return mix(h ^ peer.port());
  }

  private static long mix(long z) {
    z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
    z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
    return z ^ (z >>> 31);
  }
}
