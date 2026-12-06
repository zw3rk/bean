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

  /**
   * CN53/CN54: peers held off for a bounded time, not banned for the process lifetime. The
   * reference ends only the ChainSync client of a peer whose chain shares none of our points
   * (IntersectNotFound) or that rolls back past our k (RolledBackPastIntersection) and leaves the
   * peer eligible for retry. Value: the {@link #nanoClock} reading at which the cooldown ends.
   */
  private final Map<String, Long> cooling = new HashMap<>();

  /** Monotonic clock for {@link #cooling}; replaced by tests. */
  private java.util.function.LongSupplier nanoClock = System::nanoTime;

  /** Test seam: replace the monotonic clock behind {@link #cooldown}. */
  synchronized void setNanoClock(java.util.function.LongSupplier clock) {
    this.nanoClock = clock;
  }

  /**
   * #183 (LF-2): the operator-configured trust anchors ({@code --peers} / {@code --target} /
   * bootstrap peers). A trusted peer is <b>never</b> added to the ban set — {@link #ban} is a no-op
   * for it — so a {@code >k} deep-fork (or any other adversary reason) can never remove bean's path
   * back to the canonical chain the seed defines and wedge the node. Default empty (no anchors ⇒
   * every peer is bannable, byte-identical to before this fix). An immutable copy.
   */
  private Set<String> trusted = Set.of();

  public CandidateRegistry(int maxPeers) {
    if (maxPeers < 1) {
      throw new IllegalArgumentException("maxPeers must be positive: " + maxPeers);
    }
    this.maxPeers = maxPeers;
  }

  /**
   * #183: declare the operator-trusted peers that must never be banned (the central guarantee that
   * a configured seed is exempt from every adversary ban). Called before the follow starts; an
   * immutable copy is taken.
   */
  public synchronized void setTrustedPeers(Set<String> trustedPeers) {
    this.trusted = trustedPeers == null ? Set.of() : Set.copyOf(trustedPeers);
  }

  /** #183: whether {@code peerId} is an operator-configured trust anchor (never bannable). */
  public synchronized boolean isTrusted(String peerId) {
    return trusted.contains(peerId);
  }

  /**
   * Register (or replace, e.g. on reconnect) {@code peerId}'s candidate fragment. Returns {@code
   * false} — registering nothing — if the peer is banned, or if adding a <em>new</em> peer would
   * exceed the bound (replacing an existing peer never does).
   */
  public synchronized boolean register(String peerId, CandidateFragment fragment) {
    if (banned.contains(peerId) || isCooling(peerId)) {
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

  /**
   * Drop {@code peerId} only when its current fragment is exactly {@code expected} (reference
   * identity). A concurrent reconnect that already registered a fresh fragment keeps it: the stale
   * holder's removal then no-ops instead of wiping the new session's fragment. Returns whether the
   * fragment was removed.
   */
  public synchronized boolean removeIfFragment(String peerId, CandidateFragment expected) {
    if (expected != null && fragments.get(peerId) == expected) {
      fragments.remove(peerId);
      return true;
    }
    return false;
  }

  /**
   * Ban a misbehaving peer: drop its candidate and refuse any future registration. Returns whether
   * the peer was actually banned — {@code false} when it is an operator-trusted anchor ({@link
   * #setTrustedPeers}), which is <b>never</b> banned (#183): the seed defines the canonical chain,
   * so banning it on a {@code >k} fork would strand bean on its wrong fork and wedge the node. A
   * trusted peer's candidate is left intact so the follow can re-anchor onto its chain.
   */
  public synchronized boolean ban(String peerId) {
    if (trusted.contains(peerId)) {
      return false; // operator-trusted anchor — never banned (#183)
    }
    banned.add(peerId);
    fragments.remove(peerId);
    return true;
  }

  /**
   * FOLLOW-7: lift a ban, so {@code peerId} may register + be followed again. Returns whether the
   * peer was actually un-banned ({@code false} if it was not banned). This is the counterpart the
   * {@code banned} set previously lacked: the #77 follow-path fail-open bans each sub-quorum rejector
   * of a header <em>before</em> the quorum trips, then — when the same header flips to FAIL_OPEN (a
   * likely bean bug, not adversaries) — those earlier bans must be reversed, or each false-rejected
   * canonical header permanently costs up to {@code quorum-1} honest peers (a monotonically-growing
   * {@code banned} set that slowly strangles the follow). See {@link MultiPeerFollower}'s
   * {@code failOpenOrBan}.
   */
  public synchronized boolean unban(String peerId) {
    return banned.remove(peerId);
  }

  /**
   * Whether {@code peerId} is refused now: banned for the process, or inside a {@link #cooldown}.
   * A cooldown lapses by itself, after which the peer is eligible again.
   */
  public synchronized boolean isBanned(String peerId) {
    return banned.contains(peerId) || isCooling(peerId);
  }

  private boolean isCooling(String peerId) {
    Long until = cooling.get(peerId);
    if (until == null) {
      return false;
    }
    if (nanoClock.getAsLong() - until >= 0) {
      cooling.remove(peerId);
      return false;
    }
    return true;
  }

  /**
   * CN53/CN54: hold {@code peerId} off for {@code nanos} — drop its candidate and refuse
   * registration until the time passes — without a permanent ban. Returns {@code false} for an
   * operator-trusted anchor (never held off, as {@link #ban}) or a peer already banned.
   */
  public synchronized boolean cooldown(String peerId, long nanos) {
    if (trusted.contains(peerId) || banned.contains(peerId)) {
      return false;
    }
    cooling.put(peerId, nanoClock.getAsLong() + nanos);
    fragments.remove(peerId);
    return true;
  }

  public synchronized Optional<CandidateFragment> fragment(String peerId) {
    return Optional.ofNullable(fragments.get(peerId));
  }

  public synchronized int peerCount() {
    return fragments.size();
  }

  /** Peers banned for this process (the 📶 sync status line). */
  public synchronized int bannedCount() {
    new java.util.ArrayList<>(cooling.keySet()).forEach(this::isCooling); // expire lapsed
    return banned.size() + cooling.size();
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
