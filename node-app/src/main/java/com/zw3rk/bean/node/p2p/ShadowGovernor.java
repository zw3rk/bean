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

import com.zw3rk.bean.network.protocols.peerselection.PeerMetrics;
import com.zw3rk.bean.network.protocols.peerselection.PeerSelectionAction;
import com.zw3rk.bean.network.protocols.peerselection.PeerSelectionGovernor;
import com.zw3rk.bean.network.protocols.peerselection.PeerSelectionPolicy;
import com.zw3rk.bean.network.protocols.peerselection.PeerSelectionState;
import com.zw3rk.bean.network.protocols.peerselection.PeerSelectionTargets;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The SHADOW-stage peer-selection-governor computation: build a {@link PeerSelectionState} from a
 * snapshot of the live follow loop, rank peer quality from the live signals, and ask bean's pure
 * {@link PeerSelectionGovernor} what it <em>would</em> do. Two entry points: {@link
 * #shadow(Snapshot, PeerSelectionTargets)} ranks quality by the freshness/RTT/recency <b>proxy</b>
 * (the SHADOW de-risking stage — logs the would-be action beside what the live curation path did,
 * <b>without changing live peer selection</b>); {@link #shadow(Snapshot, PeerSelectionTargets,
 * PeerMetrics)} ranks by a supplied {@link PeerMetrics} — bean's REAL {@code MutablePeerMetrics}
 * (failures + delivery/fetch recency) — which the FLAG/ENFORCE trim in {@code MultiPeerFollower}
 * applies (lode/plan/peer-governor-rollout.md).
 *
 * <p><b>Live ↔ governor state mapping</b> (the documented bridge; see {@link #mapState}). The live
 * follow loop tracks peers as {@code host:port} <em>strings</em> with a single connected/serving
 * notion, while the governor models nested {@link PeerAddress} sets (active ⊆ established ⊆ known)
 * plus local roots and in-progress jobs. We map:
 *
 * <ul>
 *   <li>{@code known} = this cycle's ledger-peer {@code desired} sample ∪ the currently-connected
 *       peers (everything the node knows about right now);
 *   <li>{@code established} = the currently-connected peers (they have a live session);
 *   <li>{@code active} = {@code established} — the live model has no warm/hot split, it treats a
 *       connected peer as carrying the heavy protocols (ChainSync/BlockFetch start on connect), so
 *       <em>connected ≈ active</em>. This collapses the warm tier; the shadow's hot/warm
 *       distinction is therefore advisory only (documented simplification);
 *   <li>{@code localRoots} = the configured root/seed peers ({@code --peers}) that are also known —
 *       the governor never demotes or forgets these. (When the roots are not in the live known set,
 *       this is empty; roots that are not ledger-sampled and not connected simply don't appear.)
 *   <li>{@code inProgress} = this cycle's churn delta — the peers being started (a cold→warm {@code
 *       promoteCold} in flight) and stopped (a warm→cold {@code demoteWarm} in flight) — so the
 *       governor does not double-count a transition the live path is already making.
 * </ul>
 *
 * <p><b>Proxy quality ranking</b> ({@link #metrics}, used by the 2-arg {@code shadow}) collapses
 * the live signals into one score (higher = healthier, the {@link PeerMetrics} contract) with a
 * strict lexicographic priority encoded into the magnitude: <b>primary</b> candidate-tip freshness
 * (a peer at the best cross-peer tip scores highest; each block behind costs a whole unit),
 * <b>secondary</b> RTT EWMA (lower is better), <b>tertiary</b> last-served recency (more recent is
 * better). The RTT and recency terms live in fractional sub-bands below one freshness unit, so a
 * fresher peer always outranks a faster one, and RTT only matters among equally-fresh peers. The
 * 3-arg {@code shadow} bypasses this proxy and ranks by the supplied real metric instead. {@link
 * PeerSelectionPolicy#byQuality} then takes the highest-quality peers to add (promote) and the
 * lowest to remove (demote/forget).
 *
 * <p>The String ↔ {@link PeerAddress} bridge ({@link #addressFor}) is a deterministic,
 * content-addressed map: each live peer string maps to a stable synthetic {@link PeerAddress} that
 * is purely a function of the string (the governor's typed identity), and {@link Decision#peers}
 * reverse-maps the action's addresses back to the live strings. Determinism is what lets the metric
 * overload work: the follow loop keys {@code MutablePeerMetrics} by {@link #addressFor} too, so the
 * governor's typed addresses resolve directly against the real metric without a shared per-cycle
 * table. The address value is opaque (never connected to).
 */
public final class ShadowGovernor {

  private ShadowGovernor() {}

  /**
   * A snapshot of the live follow loop's peer-selection inputs for one shadow computation. All sets
   * are {@code host:port} strings (the live peer identity); the per-peer maps are sparse (a peer
   * absent from a map has no information for that signal).
   *
   * @param desired this reconcile cycle's ledger-peer sample (the live {@code peerSupplier.get()})
   * @param connected peers with a live session right now (the live {@code sessions} keys)
   * @param hot peers currently CONSUMING our fork choice — the registry's candidate-tip keys (#64
   *     warm/hot split). A subset of {@code connected}: a warm peer holds a session (diffusing our
   *     chain) without consuming. Maps to the governor's {@code active} (heavy protocols). When the
   *     split is off ({@code --warm-pool} disabled) every connected peer is hot, so {@code hot ==
   *     connected} and the mapping collapses to the legacy {@code active == established}.
   * @param localRoots the configured root/seed peers ({@code --peers}) — never demoted/forgotten
   * @param tipBlockNo each connected peer's current candidate-tip block number (freshness signal)
   * @param rttNanos each peer's smoothed (EWMA) KeepAlive RTT in nanoseconds (latency signal)
   * @param lastServedMillis wall-clock millis each peer last delivered an adopted run (recency)
   */
  public record Snapshot(
      Set<String> desired,
      Set<String> connected,
      Set<String> hot,
      Set<String> localRoots,
      Map<String, Long> tipBlockNo,
      Map<String, Double> rttNanos,
      Map<String, Long> lastServedMillis) {

    public Snapshot {
      desired = Set.copyOf(desired);
      connected = Set.copyOf(connected);
      hot = Set.copyOf(hot);
      localRoots = Set.copyOf(localRoots);
      tipBlockNo = Map.copyOf(tipBlockNo);
      rttNanos = Map.copyOf(rttNanos);
      lastServedMillis = Map.copyOf(lastServedMillis);
    }

    /**
     * Back-compat: build a snapshot with no warm/hot split — every connected peer is hot ({@code
     * hot == connected}), the legacy flat connect-all model. Keeps the SHADOW/OFF path and the
     * existing tests byte-identical; the warm/hot-aware path uses the canonical constructor with an
     * explicit (smaller) hot set.
     */
    public Snapshot(
        Set<String> desired,
        Set<String> connected,
        Set<String> localRoots,
        Map<String, Long> tipBlockNo,
        Map<String, Double> rttNanos,
        Map<String, Long> lastServedMillis) {
      this(desired, connected, connected, localRoots, tipBlockNo, rttNanos, lastServedMillis);
    }
  }

  /**
   * The result of one shadow computation: the governor's would-be action (empty = quiescent), the
   * {@link PeerSelectionState} it was computed from (for logging / assertions), and the reverse
   * bridge to recover the live {@code host:port} strings from the action's typed addresses.
   */
  public static final class Decision {
    private final Optional<PeerSelectionAction> action;
    private final PeerSelectionState state;
    private final Map<PeerAddress, String> reverse;

    private Decision(
        Optional<PeerSelectionAction> action,
        PeerSelectionState state,
        Map<PeerAddress, String> reverse) {
      this.action = action;
      this.state = state;
      this.reverse = reverse;
    }

    /** The governor's would-be action, or empty if the (shadow) peer sets are within target. */
    public Optional<PeerSelectionAction> action() {
      return action;
    }

    /** The mapped governor state this decision was computed from. */
    public PeerSelectionState state() {
      return state;
    }

    /** Reverse-map a set of the action's typed addresses back to live {@code host:port} strings. */
    public Set<String> peers(Set<PeerAddress> addrs) {
      Set<String> out = new LinkedHashSet<>();
      for (PeerAddress a : addrs) {
        String s = reverse.get(a);
        if (s != null) {
          out.add(s);
        }
      }
      return out;
    }

    /** The live peers named by the action (empty for a peer-share or a quiescent decision). */
    public Set<String> actionPeers() {
      return action
          .map(
              a ->
                  switch (a) {
                    case PeerSelectionAction.PromoteCold p -> peers(p.peers());
                    case PeerSelectionAction.PromoteWarm p -> peers(p.peers());
                    case PeerSelectionAction.DemoteHot p -> peers(p.peers());
                    case PeerSelectionAction.DemoteWarm p -> peers(p.peers());
                    case PeerSelectionAction.ForgetCold p -> peers(p.peers());
                    case PeerSelectionAction.RequestPeerShare ignored -> Set.<String>of();
                  })
          .orElseGet(Set::of);
    }

    /** A short human-readable form of the action for the log line. */
    public String describe() {
      return action
          .map(
              a ->
                  switch (a) {
                    case PeerSelectionAction.PromoteCold p -> "promote-cold " + peers(p.peers());
                    case PeerSelectionAction.PromoteWarm p -> "promote-warm " + peers(p.peers());
                    case PeerSelectionAction.DemoteHot p -> "demote-hot " + peers(p.peers());
                    case PeerSelectionAction.DemoteWarm p -> "demote-warm " + peers(p.peers());
                    case PeerSelectionAction.ForgetCold p -> "forget-cold " + peers(p.peers());
                    case PeerSelectionAction.RequestPeerShare r ->
                        "request-peer-share " + r.amount();
                  })
          .orElse("quiescent");
    }
  }

  /**
   * Compute the governor's would-be action for this live snapshot, ranking peer quality by the
   * freshness/RTT/recency <b>proxy</b> ({@link #metrics}). Retained for back-compat (the SHADOW
   * comparison + the proxy-driven tests); it simply defers to the metric overload with the proxy as
   * the quality function. Pure and total over any sane snapshot (an empty snapshot is quiescent,
   * never a throw) so the caller's shadow block can rely on it; the loop still wraps the whole call
   * in a swallow-everything guard for defence in depth.
   */
  public static Decision shadow(Snapshot s, PeerSelectionTargets targets) {
    return shadow(s, targets, metrics(s, buildForward(s)));
  }

  /**
   * As {@link #shadow(Snapshot, PeerSelectionTargets)} but rank peer quality by the supplied {@link
   * PeerMetrics} <b>directly</b> — bean's REAL per-peer quality (the follow loop's {@code
   * MutablePeerMetrics}: connection failures + delivery/fetch recency) instead of the
   * freshness/RTT/recency proxy. The metric must be keyed by {@link #addressFor} addresses (the
   * governor's typed identity for each live peer string); the follow loop's hooks
   * (markServed/markFetched/recordFailure) key it the same way, so {@link
   * PeerSelectionPolicy#byQuality} resolves each governor address back to its live quality. The
   * proxy overload above is the special case where {@code quality} is {@link #metrics}.
   */
  public static Decision shadow(Snapshot s, PeerSelectionTargets targets, PeerMetrics quality) {
    Map<String, PeerAddress> forward = buildForward(s);
    Map<PeerAddress, String> reverse = new LinkedHashMap<>();
    forward.forEach((str, addr) -> reverse.put(addr, str));

    PeerSelectionState state = mapState(s, forward);
    Optional<PeerSelectionAction> action =
        PeerSelectionGovernor.decide(state, targets, PeerSelectionPolicy.byQuality(quality));
    return new Decision(action, state, reverse);
  }

  /**
   * The per-snapshot String → {@link PeerAddress} bridge over the union of every peer mentioned
   * (desired ∪ connected ∪ localRoots), deterministic via {@link #addressFor}. Insertion order
   * (desired first) is preserved so the policy's stable tiebreak is reproducible.
   */
  private static Map<String, PeerAddress> buildForward(Snapshot s) {
    Map<String, PeerAddress> forward = new LinkedHashMap<>();
    s.desired().forEach(p -> forward.putIfAbsent(p, addressFor(p)));
    s.connected().forEach(p -> forward.putIfAbsent(p, addressFor(p)));
    s.hot().forEach(p -> forward.putIfAbsent(p, addressFor(p))); // hot ⊆ connected, defensive
    s.localRoots().forEach(p -> forward.putIfAbsent(p, addressFor(p)));
    return forward;
  }

  /**
   * Build the governor state from the live snapshot per the class-doc mapping. {@code established =
   * connected}; {@code active = hot ∩ connected} (the consuming set — equals {@code connected} when
   * the warm/hot split is off, #64); {@code known = desired ∪ connected}; {@code localRoots = roots
   * ∩ known}; {@code inProgress} = the start (promoteCold) / stop (demoteWarm) delta this cycle.
   * With a real split ({@code hot ⊊ connected}) the governor's over-active {@code DemoteHot} fires
   * against the HOT set when it exceeds the active target — exactly the warm/hot quality trim Stage
   * 2 makes meaningful (before, {@code active == established}, so it fired only on churn
   * transients).
   */
  static PeerSelectionState mapState(Snapshot s, Map<String, PeerAddress> forward) {
    Set<PeerAddress> connected = addrs(s.connected(), forward);
    // active = hot ∩ established (the state invariant requires active ⊆ established); hot is
    // already
    // a subset of connected on the live path, the intersect is belt-and-braces against a stray key.
    Set<PeerAddress> active =
        addrs(s.hot(), forward).stream()
            .filter(connected::contains)
            .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
    Set<PeerAddress> known = new LinkedHashSet<>();
    known.addAll(addrs(s.desired(), forward));
    known.addAll(connected); // desired ∪ connected
    // local roots that the node actually knows about (the state invariant requires roots ⊆ known)
    Set<PeerAddress> localRoots = new LinkedHashSet<>();
    for (String r : s.localRoots()) {
      PeerAddress a = forward.get(r);
      if (a != null && known.contains(a)) {
        localRoots.add(a);
      }
    }
    // In-progress = the live churn delta: peers desired-but-not-connected are being STARTED (a
    // cold→warm promotion in flight); peers connected-but-not-desired are being STOPPED (a
    // warm→cold demotion in flight). Mirrors MultiPeerFollower.delta(connected, desired).
    Set<PeerAddress> starting = new LinkedHashSet<>();
    for (String d : s.desired()) {
      if (!s.connected().contains(d)) {
        starting.add(forward.get(d));
      }
    }
    Set<PeerAddress> stopping = new LinkedHashSet<>();
    for (String c : s.connected()) {
      if (!s.desired().contains(c)) {
        stopping.add(forward.get(c));
      }
    }
    PeerSelectionState.InProgress inProgress =
        new PeerSelectionState.InProgress(starting, Set.of(), Set.of(), stopping);
    // established = connected; active = hot (the consuming set, == connected when the split is
    // off).
    return new PeerSelectionState(known, connected, active, localRoots, inProgress);
  }

  // --- quality ranking -------------------------------------------------------

  /**
   * RTT sub-band width below one freshness unit: a peer that is fresher (≥1 block closer to the
   * best tip) always outranks one that is merely faster, because the RTT term is bounded to [0,
   * {@value}) — strictly less than the one-unit gap a freshness difference produces.
   */
  private static final double RTT_BAND = 0.5;

  /** Recency sub-band width below the RTT band — recency only breaks an (effective) RTT tie. */
  private static final double RECENCY_BAND = RTT_BAND / 1_000.0;

  /**
   * The largest tip-lag (blocks behind the best peer) the freshness term distinguishes; deeper lags
   * all score the same floor. Bounds the score so a far-behind catch-up peer cannot produce a wild
   * magnitude, while still ordering the steady-state ±a-few-blocks jitter the governor cares about.
   */
  private static final long MAX_TRACKED_LAG = 1_000L;

  /**
   * A {@link PeerMetrics} over the synthetic addresses, ranking by the live signals (higher =
   * healthier) with freshness ≫ RTT ≫ recency lexicographic priority encoded into one score. See
   * the class doc.
   */
  static PeerMetrics metrics(Snapshot s, Map<String, PeerAddress> forward) {
    long bestTip = bestTip(s.tipBlockNo());
    // RTT range across known peers, to normalise the secondary term into [0, RTT_BAND).
    double minRtt = Double.POSITIVE_INFINITY;
    double maxRtt = Double.NEGATIVE_INFINITY;
    for (double v : s.rttNanos().values()) {
      minRtt = Math.min(minRtt, v);
      maxRtt = Math.max(maxRtt, v);
    }
    final double loRtt = minRtt;
    final double rttSpan = maxRtt - minRtt;
    // Recency range, to normalise the tertiary term into [0, RECENCY_BAND).
    long minServed = Long.MAX_VALUE;
    long maxServed = Long.MIN_VALUE;
    for (long v : s.lastServedMillis().values()) {
      minServed = Math.min(minServed, v);
      maxServed = Math.max(maxServed, v);
    }
    final long loServed = minServed;
    final long servedSpan = maxServed - minServed;

    // Reverse the synthetic→string map once so the metric can look signals up by the live string.
    Map<PeerAddress, String> rev = new LinkedHashMap<>();
    forward.forEach((str, addr) -> rev.put(addr, str));

    return peer -> {
      String id = rev.get(peer);
      if (id == null) {
        return Double.NEGATIVE_INFINITY; // an address we never assigned — rank it worst
      }
      // Primary: freshness. 0 at the best tip; −1 per block behind (clamped); a peer with no tip
      // yet is treated as the deepest laggard (it has delivered nothing to select).
      Long tip = s.tipBlockNo().get(id);
      long lag =
          (tip == null) ? MAX_TRACKED_LAG : Math.min(MAX_TRACKED_LAG, Math.max(0, bestTip - tip));
      double freshness = -(double) lag;
      // Secondary: RTT, lower is better. Mid-band when unknown (so a peer with RTT info ranks by
      // it while peers without sit neutrally between the fastest and slowest).
      Double rtt = s.rttNanos().get(id);
      double rttTerm;
      if (rtt == null || rttSpan <= 0.0) {
        rttTerm = RTT_BAND / 2.0;
      } else {
        rttTerm = RTT_BAND * (1.0 - (rtt - loRtt) / rttSpan); // fastest → RTT_BAND, slowest → 0
      }
      // Tertiary: recency, more recent is better. Mid-band when unknown.
      Long served = s.lastServedMillis().get(id);
      double recencyTerm;
      if (served == null || servedSpan <= 0L) {
        recencyTerm = RECENCY_BAND / 2.0;
      } else {
        recencyTerm = RECENCY_BAND * ((double) (served - loServed) / servedSpan);
      }
      return freshness + rttTerm + recencyTerm;
    };
  }

  /** The best (highest) candidate-tip block number across peers, or 0 if none is known. */
  private static long bestTip(Map<String, Long> tipBlockNo) {
    long best = Long.MIN_VALUE;
    for (long v : tipBlockNo.values()) {
      best = Math.max(best, v);
    }
    return best == Long.MIN_VALUE ? 0L : best;
  }

  // --- the String ↔ PeerAddress bridge ---------------------------------------

  /** Map a set of peer strings to their content-addressed identities (insertion-ordered). */
  private static Set<PeerAddress> addrs(Set<String> peers, Map<String, PeerAddress> forward) {
    Set<PeerAddress> out = new LinkedHashSet<>();
    for (String p : peers) {
      PeerAddress a = forward.get(p);
      if (a != null) {
        out.add(a);
      }
    }
    return out;
  }

  /**
   * The governor identity for a live {@code host:port} peer string: a deterministic,
   * content-addressed {@link PeerAddress} — a pure function of the string, stable across calls and
   * processes. It is an <b>opaque key only</b>: the shadow/governor never connects to it ({@link
   * Decision#peers} reverse-maps it back to the live string), so any 32-bit value serves. Being a
   * pure function of the string is the crux of the metric feed (#64): the follow loop's quality
   * hooks key {@code MutablePeerMetrics} by this same address ({@code markServed}/{@code
   * markFetched}/{@code recordFailure}), and this class's {@code forward} map maps each peer to the
   * same address — so {@link #shadow(Snapshot, PeerSelectionTargets, PeerMetrics)} can rank the
   * governor's typed addresses against the real metric <em>without</em> sharing a per-cycle
   * assignment table. Distinct peer strings collide only with ~2^-32 probability over the tens of
   * live peers — an advisory, flag-gated mis-attribution at worst, never a correctness issue on the
   * default OFF path.
   */
  public static PeerAddress addressFor(String peer) {
    return new PeerAddress.Ipv4(mix(peer) & PeerAddress.MAX_WORD32, 0);
  }

  /**
   * A stable avalanche of {@link String#hashCode()} (itself spec-stable) so distinct peer strings
   * spread across the whole 32-bit address word, minimising collisions among the live peers.
   */
  private static long mix(String peer) {
    long x = peer.hashCode() & 0xFFFF_FFFFL;
    x = (x ^ (x >>> 16)) * 0x7feb_352dL & 0xFFFF_FFFFL;
    x = (x ^ (x >>> 15)) * 0x846c_a68bL & 0xFFFF_FFFFL;
    return (x ^ (x >>> 16)) & 0xFFFF_FFFFL;
  }
}
