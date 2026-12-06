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
package com.zw3rk.bean.node;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * #77: which <em>distinct</em> peers have rejected each header hash on the follow path — the
 * evidence {@link FailOpenDecision} classifies. Confined mutable state: each peer's {@link
 * MultiPeerFollower#runPeer} virtual thread records rejects concurrently, so every method is {@code
 * synchronized}; the tracker is a bounded LRU (oldest header hash evicted past {@code maxHashes})
 * so a long-lived node never accumulates rejected-hash evidence without bound. Rejects are rare (a
 * real bug or an adversary), so the bound is generous and the eviction essentially never fires in
 * normal operation.
 */
final class FollowRejectTracker {

  /**
   * The distinct rejectors of one header hash after a {@link #record}, and whether the recording
   * peer was <em>newly</em> seen for that hash (so the caller can alert once per new distinct peer
   * rather than on every reconnect-poll re-offer of the same header from the same peer).
   *
   * @param rejectors an immutable snapshot of the distinct rejecting peers (safe to hand to {@link
   *     FailOpenDecision#classify})
   * @param added true iff this call added the peer to the hash's rejector set for the first time
   */
  record Snapshot(Set<String> rejectors, boolean added) {}

  private final int maxHashes;

  // Access-order LRU (AD10): record() refreshes recency, so a hot hash survives a flood of junk
  // hashes; removeEldestEntry drops the least-recently-recorded hash once we exceed the bound.
  private final LinkedHashMap<String, LinkedHashSet<String>> byHash;

  FollowRejectTracker(int maxHashes) {
    this.maxHashes = Math.max(1, maxHashes);
    this.byHash =
        new LinkedHashMap<>(64, 0.75f, true) {
          @Override
          protected boolean removeEldestEntry(Map.Entry<String, LinkedHashSet<String>> eldest) {
            return size() > FollowRejectTracker.this.maxHashes;
          }
        };
  }

  /**
   * Record that {@code peer} rejected the header with hash {@code headerHashHex}, and return the
   * resulting distinct-rejector snapshot. Idempotent for a repeat (peer, hash): the set is
   * unchanged and {@link Snapshot#added()} is false.
   */
  synchronized Snapshot record(String headerHashHex, String peer) {
    LinkedHashSet<String> set = byHash.get(headerHashHex); // access-order: refreshes recency
    if (set == null) {
      set = new LinkedHashSet<>();
      byHash.put(headerHashHex, set);
    }
    boolean added = set.add(peer);
    return new Snapshot(Set.copyOf(set), added);
  }

  /** The number of header hashes currently tracked (for tests + the LRU bound assertion). */
  synchronized int trackedHashes() {
    return byHash.size();
  }
}
