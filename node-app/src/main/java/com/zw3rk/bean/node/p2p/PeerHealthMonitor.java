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

import com.zw3rk.bean.node.p2p.PeerHealth.Observation;
import com.zw3rk.bean.node.p2p.PeerHealth.Thresholds;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Stateful driver around the pure {@link PeerHealth} classifier. Each {@link #tick} it diffs the
 * latest per-peer candidate-tip heights against the previous snapshot to maintain each peer's
 * <em>last-advance</em> time (no per-header instrumentation needed — the registry already surfaces
 * the tips), classifies, and records an eviction <b>cool-down</b> so a just-dropped peer is not
 * immediately re-dialed by the top-up reconcile.
 *
 * <p>The "best" height is the max across the <em>peers</em> (the network's view), deliberately
 * excluding our own tip: when we forge, our tip jumps ahead of the network for a beat, and the
 * peers are not "slow" for not yet having our unadopted block. So a quiet network and a just-forged
 * tip both leave every peer at lag&nbsp;0 ⇒ no false eviction; a genuine global freeze is left to
 * the {@code FollowStallWatchdog} backstop.
 *
 * <p>Confined mutable state (rule: documented). {@code synchronized} — the follow loop ticks it
 * while peer threads register tips on the registry; the maps are small (one entry per followed
 * peer) so the lock is uncontended.
 */
public final class PeerHealthMonitor {

  private final Thresholds thresholds;
  private final long cooldownMillis;

  private final Map<String, Long> height = new HashMap<>(); // last observed tip height
  private final Map<String, Long> lastAdvanceMillis = new HashMap<>();
  private final Map<String, Long> firstSeenMillis = new HashMap<>();
  private final Map<String, Long> cooldownUntilMillis = new HashMap<>();

  public PeerHealthMonitor(Thresholds thresholds, long cooldownMillis) {
    this.thresholds = thresholds;
    this.cooldownMillis = cooldownMillis;
  }

  /**
   * Observe the followed peers' current tip heights and return the peers to evict this tick.
   *
   * @param peerTipHeights each peer's current candidate-tip block number (peers with no headers yet
   *     are absent) — from {@code CandidateRegistry.candidateTips()}
   * @param followed the currently-followed peer set (state for any peer not in it is forgotten)
   */
  public synchronized Set<String> tick(
      Map<String, Long> peerTipHeights, Set<String> followed, long now) {
    return tick(peerTipHeights, Map.of(), followed, now);
  }

  /**
   * As {@link #tick(Map, Set, long)} but also fed each peer's smoothed <b>tip-delivery lag</b>
   * (millis behind the fastest deliverer) so {@link PeerHealth} can apply the slow-tip gate
   * (adoption-latency.md Part B / Increment 3). Absent from the map ⇒ no reading yet ⇒ the peer is
   * never slow-tip-evicted (hysteresis). When the thresholds leave the slow-tip gate off (the
   * default) the lag map is ignored entirely — byte-identical to the 3-arg tick.
   *
   * @param tipLagMillis per-peer smoothed tip-delivery lag (peers with no reading are absent)
   */
  public synchronized Set<String> tick(
      Map<String, Long> peerTipHeights,
      Map<String, Double> tipLagMillis,
      Set<String> followed,
      long now) {
    forget(followed);
    long best = Long.MIN_VALUE;
    for (String peer : followed) {
      firstSeenMillis.putIfAbsent(peer, now);
      Long h = peerTipHeights.get(peer);
      if (h != null) {
        Long prev = height.get(peer);
        if (prev == null || h > prev) {
          lastAdvanceMillis.put(peer, now);
        }
        height.put(peer, h);
        best = Math.max(best, h);
      }
    }
    // When the FRONTIER (best height) last advanced — the max last-advance among the peers actually
    // at the best height. The lag grace is measured against THIS, not wall-clock (see
    // PeerHealth.verdict): a peer keeping pace with a slow/bursty field (the single-upstream
    // hub-and-spoke net — leios: blocks many seconds apart, streamed in staggered bursts) is not
    // churn-evicted, while a peer that genuinely stops advancing while the frontier climbs still
    // is.
    // Using only the front-runners (not the global max last-advance) keeps a freshly-dialed low
    // peer
    // — whose first header lands at `now` — from inflating the reference to `now` and re-arming the
    // wall-clock behaviour. Defaults to `now` when no peer has a height yet (only the silent gate
    // applies then).
    long frontierLastAdvance = Long.MIN_VALUE;
    for (String peer : followed) {
      Long h = height.get(peer);
      if (h != null && h == best) {
        frontierLastAdvance =
            Math.max(frontierLastAdvance, lastAdvanceMillis.getOrDefault(peer, now));
      }
    }
    if (frontierLastAdvance == Long.MIN_VALUE) {
      frontierLastAdvance = now; // no peer has a height ⇒ nothing to measure the grace against
    }
    List<Observation> observations = new ArrayList<>(followed.size());
    for (String peer : followed) {
      OptionalLong h =
          height.containsKey(peer) ? OptionalLong.of(height.get(peer)) : OptionalLong.empty();
      long lastAdvance = lastAdvanceMillis.getOrDefault(peer, firstSeenMillis.get(peer));
      Double lag = tipLagMillis.get(peer);
      OptionalDouble tl = lag == null ? OptionalDouble.empty() : OptionalDouble.of(lag);
      observations.add(new Observation(peer, h, lastAdvance, firstSeenMillis.get(peer), tl));
    }
    Set<String> evict =
        PeerHealth.evictions(observations, best, now, frontierLastAdvance, thresholds);
    for (String peer : evict) {
      cooldownUntilMillis.put(peer, now + cooldownMillis);
    }
    cooldownUntilMillis.values().removeIf(until -> until <= now); // expired cool-downs
    return evict;
  }

  /** Whether {@code peer} was evicted recently and should not yet be re-dialed. */
  public synchronized boolean coolingDown(String peer, long now) {
    Long until = cooldownUntilMillis.get(peer);
    return until != null && until > now;
  }

  /** Test/inspection: whether the monitor currently holds any state for {@code peer}. */
  synchronized boolean tracks(String peer) {
    return height.containsKey(peer) || firstSeenMillis.containsKey(peer);
  }

  private void forget(Set<String> followed) {
    height.keySet().retainAll(followed);
    lastAdvanceMillis.keySet().retainAll(followed);
    firstSeenMillis.keySet().retainAll(followed);
    // cooldownUntilMillis is intentionally NOT pruned by `followed` — a peer is removed from the
    // followed set precisely when evicted, and its cool-down must outlive that removal to keep it
    // from being re-dialed. Expired cool-downs are pruned by time in tick().
  }
}
