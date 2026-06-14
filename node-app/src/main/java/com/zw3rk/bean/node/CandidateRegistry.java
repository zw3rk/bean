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

import com.zw3rk.bean.consensus.CandidateFragment;
import com.zw3rk.bean.consensus.SelectView;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Stage E1/E4: the multi-peer candidate registry — one {@link CandidateFragment} per peer, plus the
 * peer lifecycle (bound the concurrent peer count, ban a misbehaving peer). The follower registers
 * a fragment per connected peer and surfaces every peer's current candidate tip for cross-peer
 * selection ({@link com.zw3rk.bean.consensus.MultiPeerSelection}); a peer that serves an
 * invalid header / body or a {@code >k} fork is {@link #ban banned} — its candidate dropped and
 * re-registration refused.
 *
 * <p>All methods are {@code synchronized}: peer sessions register/update on their own virtual
 * threads while selection reads the tips. Each peer owns its own fragment, so the registry only
 * guards the membership map + ban set, not the fragments' internals.
 */
public final class CandidateRegistry {

  private final int maxPeers;
  private final Map<String, CandidateFragment> fragments = new HashMap<>();
  private final Set<String> banned = new HashSet<>();

  public CandidateRegistry(int maxPeers) {
    if (maxPeers < 1) {
      throw new IllegalArgumentException("maxPeers must be positive: " + maxPeers);
    }
    this.maxPeers = maxPeers;
  }

  /**
   * Register (or replace, e.g. on reconnect) {@code peerId}'s candidate fragment. Returns {@code
   * false} — registering nothing — if the peer is banned, or if adding a <em>new</em> peer would
   * exceed the bound (replacing an existing peer never does).
   */
  public synchronized boolean register(String peerId, CandidateFragment fragment) {
    if (banned.contains(peerId)) {
      return false;
    }
    if (!fragments.containsKey(peerId) && fragments.size() >= maxPeers) {
      return false; // at the peer bound
    }
    fragments.put(peerId, fragment);
    return true;
  }

  /** Drop a peer (e.g. a clean disconnect) without banning it — it may reconnect later. */
  public synchronized void remove(String peerId) {
    fragments.remove(peerId);
  }

  /** Ban a misbehaving peer: drop its candidate and refuse any future registration. */
  public synchronized void ban(String peerId) {
    banned.add(peerId);
    fragments.remove(peerId);
  }

  public synchronized boolean isBanned(String peerId) {
    return banned.contains(peerId);
  }

  public synchronized Optional<CandidateFragment> fragment(String peerId) {
    return Optional.ofNullable(fragments.get(peerId));
  }

  public synchronized int peerCount() {
    return fragments.size();
  }

  /**
   * Each peer's current candidate tip (peers with no headers yet are omitted) — a snapshot copy.
   */
  public synchronized Map<String, SelectView> candidateTips() {
    Map<String, SelectView> tips = new HashMap<>();
    fragments.forEach((peer, frag) -> frag.tip().ifPresent(tip -> tips.put(peer, tip)));
    return tips;
  }
}
