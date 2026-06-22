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

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Fast per-peer health classifier — the primary signal for evicting slow/stalled ledger-peers so
 * the producer stays caught-up at its leader slot (lode/plan/peer-fast-eviction.md). It replaces
 * the 150&nbsp;s {@code FollowStallWatchdog} backstop as the <em>primary</em> liveness signal.
 *
 * <p><b>Relative, not absolute.</b> A peer is evicted only when it falls behind <em>the other
 * peers</em>, never merely behind wall-clock — so a genuinely quiet network (no peer advancing) is
 * never mistaken for a stall. The strict best peer has lag&nbsp;0 and is therefore never lagging; a
 * {@code minKeep} floor bounds how many peers a single tick may drop so the follow is never
 * stranded and churn stays bounded.
 *
 * <p>Pure + side-effect-free: the caller (the follow loop's health monitor) snapshots each peer's
 * tip height and advance time, calls {@link #evictions}, and closes the returned sessions.
 */
public final class PeerHealth {

  private PeerHealth() {}

  public enum Verdict {
    HEALTHY,
    /** Sustainedly behind the best peer ⇒ a slow/stuck source dragging convergence. */
    EVICT_LAGGING,
    /** Connected but delivered no usable headers for too long ⇒ dead/unresponsive. */
    EVICT_SILENT
  }

  /**
   * A peer's health inputs at one instant.
   *
   * @param height the peer's latest candidate-tip block number, or {@link OptionalLong#empty()} if
   *     it has delivered no headers yet
   * @param lastAdvanceMillis wall-clock millis when {@code height} last increased
   * @param firstSeenMillis wall-clock millis when the peer was first added to the followed set
   */
  public record Observation(
      String peer, OptionalLong height, long lastAdvanceMillis, long firstSeenMillis) {}

  /**
   * @param lagBlocks evict a peer this many blocks (or more) behind the best peer
   * @param lagGraceMillis …only once it has been behind that long with no advance (ride out jitter)
   * @param silentMillis evict a connected peer that delivered no headers for this long
   * @param minKeep never drop below this many peers in a single tick (floor + churn bound)
   */
  public record Thresholds(int lagBlocks, long lagGraceMillis, long silentMillis, int minKeep) {}

  /**
   * Classify a single peer. {@code bestHeight} is the max tip height across all peers (+ our tip).
   */
  public static Verdict verdict(Observation o, long bestHeight, long now, Thresholds t) {
    if (o.height().isEmpty()) {
      // Never delivered a header: only evict once past the connect grace, so a freshly-dialed peer
      // that is still negotiating/streaming its first run is not dropped prematurely.
      return now - o.firstSeenMillis() > t.silentMillis() ? Verdict.EVICT_SILENT : Verdict.HEALTHY;
    }
    long lag = bestHeight - o.height().getAsLong();
    if (lag >= t.lagBlocks() && now - o.lastAdvanceMillis() >= t.lagGraceMillis()) {
      return Verdict.EVICT_LAGGING;
    }
    return Verdict.HEALTHY;
  }

  /**
   * The set of peers to evict this tick, worst-first and capped so at least {@code minKeep} peers
   * remain. Dead/silent peers (which contribute nothing) are dropped ahead of merely-lagging ones;
   * among lagging peers the most-behind go first.
   */
  public static Set<String> evictions(
      Collection<Observation> peers, long bestHeight, long now, Thresholds t) {
    record Scored(String peer, boolean silent, long magnitude) {}
    List<Scored> candidates = new ArrayList<>();
    for (Observation o : peers) {
      Verdict v = verdict(o, bestHeight, now, t);
      if (v == Verdict.HEALTHY) {
        continue;
      }
      boolean silent = v == Verdict.EVICT_SILENT;
      long magnitude = silent ? now - o.firstSeenMillis() : bestHeight - o.height().getAsLong();
      candidates.add(new Scored(o.peer(), silent, magnitude));
    }
    // Worst first: silent before lagging; within each, larger magnitude first.
    candidates.sort(
        Comparator.comparing(Scored::silent)
            .reversed()
            .thenComparing(Comparator.comparingLong(Scored::magnitude).reversed()));
    int cap = Math.max(0, peers.size() - t.minKeep());
    Set<String> out = new LinkedHashSet<>();
    for (Scored s : candidates) {
      if (out.size() >= cap) {
        break;
      }
      out.add(s.peer());
    }
    return out;
  }
}
