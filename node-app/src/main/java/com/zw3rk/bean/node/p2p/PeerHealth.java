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
import java.util.OptionalDouble;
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
    EVICT_SILENT,
    /**
     * adoption-latency.md Part B / Increment 3: on the right chain (clears the coarse block gate)
     * but chronically slow to <em>hand us</em> each new tip — its smoothed tip-delivery lag exceeds
     * the threshold. Such a peer never trips {@link #EVICT_LAGGING} yet drags the producer's tip
     * 1–2 blocks/seconds back, which is exactly enough to lose the forge propagation race. Enabled
     * only when {@link Thresholds#slowTipLagMillis} is present ({@code --peer-rank tip-delivery}).
     */
    EVICT_SLOW_TIP
  }

  /**
   * A peer's health inputs at one instant.
   *
   * @param height the peer's latest candidate-tip block number, or {@link OptionalLong#empty()} if
   *     it has delivered no headers yet
   * @param lastAdvanceMillis wall-clock millis when {@code height} last increased
   * @param firstSeenMillis wall-clock millis when the peer was first added to the followed set
   * @param tipLagMillis the peer's smoothed tip-delivery lag (millis behind the fastest deliverer),
   *     or {@link OptionalDouble#empty()} when no reading yet — the slow-tip signal (Increment 3)
   */
  public record Observation(
      String peer,
      OptionalLong height,
      long lastAdvanceMillis,
      long firstSeenMillis,
      OptionalDouble tipLagMillis) {

    /** Legacy 4-arg form (no tip-delivery signal) — the slow-tip gate then never fires. */
    public Observation(
        String peer, OptionalLong height, long lastAdvanceMillis, long firstSeenMillis) {
      this(peer, height, lastAdvanceMillis, firstSeenMillis, OptionalDouble.empty());
    }
  }

  /**
   * @param lagBlocks evict a peer this many blocks (or more) behind the best peer
   * @param lagGraceMillis …only once it has been behind that long with no advance (ride out jitter)
   * @param silentMillis evict a connected peer that delivered no headers for this long
   * @param minKeep never drop below this many peers in a single tick (floor + churn bound)
   * @param slowTipLagMillis when present, also evict a peer whose smoothed tip-delivery lag exceeds
   *     this (Increment 3); empty ⇒ the slow-tip gate is off (byte-identical to the legacy gates)
   */
  public record Thresholds(
      int lagBlocks,
      long lagGraceMillis,
      long silentMillis,
      int minKeep,
      OptionalLong slowTipLagMillis) {

    /** Legacy 4-arg form — the slow-tip gate disabled. */
    public Thresholds(int lagBlocks, long lagGraceMillis, long silentMillis, int minKeep) {
      this(lagBlocks, lagGraceMillis, silentMillis, minKeep, OptionalLong.empty());
    }
  }

  /**
   * Classify a single peer, measuring the lag grace against wall-clock ({@code fieldLastAdvance ==
   * now}). Kept for the direct callers/tests; the {@link PeerHealthMonitor} uses the 5-arg
   * field-relative form below.
   */
  public static Verdict verdict(Observation o, long bestHeight, long now, Thresholds t) {
    return verdict(o, bestHeight, now, now, t);
  }

  /**
   * Classify a single peer. {@code bestHeight} is the max tip height across all peers (+ our tip).
   * Priority: silent (no headers) ⇒ grossly-behind ⇒ chronically-slow-tip ⇒ healthy — so the
   * coarser problems win the single verdict, and slow-tip only fires for a peer the block gate
   * misses.
   *
   * <p><b>Field-relative lag grace (residual hub-and-spoke tip-lag fix).</b> The "lagging" gate
   * measures how far behind the FIELD's own last advance this peer's last advance is — {@code
   * fieldLastAdvanceMillis - lastAdvance} — not wall-clock. On a slow/bursty net (leios: blocks
   * many seconds apart, streamed by a single hub-and-spoke upstream) the whole field pauses between
   * blocks, so a peer a few blocks behind that is KEEPING PACE (advanced within the grace of when
   * the field last advanced) is not stuck; evicting it is pointless churn — every hub lane is the
   * SAME upstream, so the reconnect just discards its {@code CandidateFragment} and re-intersects
   * from our tip, leaving bean trailing. Only a peer that falls grace-behind the field's <em>own
   * progress</em> is genuinely lagging. Since {@code fieldLastAdvanceMillis <= now}, this staleness
   * is always {@code <=} the old wall-clock staleness — it can only REDUCE eviction, never add a
   * false one; on a fast net (the field advances ~every tick ⇒ {@code fieldLastAdvance ≈ now}) it
   * is byte-identical to the wall-clock gate, so preview/preprod eviction is unchanged.
   *
   * @param fieldLastAdvanceMillis when the field (any peer) last made forward progress — the
   *     reference the lag grace is measured against; pass {@code now} for the legacy wall-clock
   *     gate
   */
  public static Verdict verdict(
      Observation o, long bestHeight, long now, long fieldLastAdvanceMillis, Thresholds t) {
    if (o.height().isEmpty()) {
      // Never delivered a header: only evict once past the connect grace, so a freshly-dialed peer
      // that is still negotiating/streaming its first run is not dropped prematurely.
      return now - o.firstSeenMillis() > t.silentMillis() ? Verdict.EVICT_SILENT : Verdict.HEALTHY;
    }
    long lag = bestHeight - o.height().getAsLong();
    // Field-relative staleness (see class/method javadoc): clamped at 0 for a peer that advanced
    // more recently than the field reference (it is at/near the front and lag is ~0 anyway).
    long staleness = Math.max(0L, fieldLastAdvanceMillis - o.lastAdvanceMillis());
    if (lag >= t.lagBlocks() && staleness >= t.lagGraceMillis()) {
      return Verdict.EVICT_LAGGING;
    }
    if (t.slowTipLagMillis().isPresent()
        && o.tipLagMillis().isPresent()
        && o.tipLagMillis().getAsDouble() > t.slowTipLagMillis().getAsLong()) {
      return Verdict.EVICT_SLOW_TIP;
    }
    return Verdict.HEALTHY;
  }

  /**
   * The set of peers to evict this tick, measuring the lag grace against wall-clock ({@code
   * fieldLastAdvance == now}). Kept for the direct callers/tests; the {@link PeerHealthMonitor}
   * uses the 5-arg field-relative form below.
   */
  public static Set<String> evictions(
      Collection<Observation> peers, long bestHeight, long now, Thresholds t) {
    return evictions(peers, bestHeight, now, now, t);
  }

  /**
   * The set of peers to evict this tick, worst-first and capped so at least {@code minKeep} peers
   * remain. Dead/silent peers (which contribute nothing) are dropped ahead of merely-lagging ones,
   * and both ahead of chronically-slow-tip ones; within each class the larger magnitude goes first.
   * The lag grace is measured against {@code fieldLastAdvanceMillis} — the field's own last advance
   * — not wall-clock, so keeping-pace peers on a slow/bursty single-upstream net are not
   * churn-evicted (see {@link #verdict(Observation, long, long, long, Thresholds)}).
   */
  public static Set<String> evictions(
      Collection<Observation> peers,
      long bestHeight,
      long now,
      long fieldLastAdvanceMillis,
      Thresholds t) {
    // rank: 0 = silent, 1 = lagging, 2 = slow-tip (lower is worse ⇒ evicted first).
    record Scored(String peer, int rank, long magnitude) {}
    List<Scored> candidates = new ArrayList<>();
    for (Observation o : peers) {
      Verdict v = verdict(o, bestHeight, now, fieldLastAdvanceMillis, t);
      Scored scored =
          switch (v) {
            case HEALTHY -> null;
            case EVICT_SILENT -> new Scored(o.peer(), 0, now - o.firstSeenMillis());
            case EVICT_LAGGING -> new Scored(o.peer(), 1, bestHeight - o.height().getAsLong());
            case EVICT_SLOW_TIP ->
                new Scored(o.peer(), 2, Math.round(o.tipLagMillis().orElse(0.0)));
          };
      if (scored != null) {
        candidates.add(scored);
      }
    }
    // Worst first: by class (silent < lagging < slow-tip), then larger magnitude within a class.
    candidates.sort(
        Comparator.comparingInt(Scored::rank)
            .thenComparing(Comparator.comparingLong(Scored::magnitude).reversed()));
    // #110 never-strand floor: NEVER evict the last/only peer, independent of minKeep. On a
    // single-source (hub-and-spoke) net — all SPO stake advertises ONE relay, the leios/magic-164
    // case — evicting the one peer that is our only path forward strands the follow (the tip froze
    // 32 h behind). A peer catching up from an old intersect looks "behind the field" for a beat;
    // dropping it there leaves no source at all. The floor keeps ≥1 peer every tick so a
    // misconfigured tiny minKeep can never reach zero; on preview/preprod (many distinct peers) it
    // is slack and behaviour is unchanged.
    int cap = Math.max(0, peers.size() - t.minKeep());
    cap = Math.min(cap, Math.max(0, peers.size() - 1));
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
