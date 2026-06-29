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
 * {@link PeerSelectionGovernor} what it <em>would</em> do — <b>without changing live peer
 * selection</b>. This is the data-gathering / de-risking stage of the staged rollout
 * (lode/plan/peer-governor-rollout.md): the loop logs this would-be action beside what the live
 * curation path ({@code MultiPeerFollower} reconcile + {@code PeerHealth} + {@code StickyPeers})
 * actually did. The flag/flip stages — where the decision would feed the followed set — are
 * reserved and not implemented here.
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
 *   <li>{@code inProgress} = this cycle's churn delta — the peers being started (a cold→warm
 *       {@code promoteCold} in flight) and stopped (a warm→cold {@code demoteWarm} in flight) — so
 *       the governor does not double-count a transition the live path is already making.
 * </ul>
 *
 * <p><b>Quality ranking</b> ({@link #metrics}) collapses the live signals into one score (higher =
 * healthier, the {@link PeerMetrics} contract) with a strict lexicographic priority encoded into
 * the magnitude: <b>primary</b> candidate-tip freshness (a peer at the best cross-peer tip scores
 * highest; each block behind costs a whole unit), <b>secondary</b> RTT EWMA (lower is better),
 * <b>tertiary</b> last-served recency (more recent is better). The RTT and recency terms live in
 * fractional sub-bands below one freshness unit, so a fresher peer always outranks a faster one,
 * and RTT only matters among equally-fresh peers. {@link PeerSelectionPolicy#byQuality} then takes
 * the highest-quality peers to add (promote) and the lowest to remove (demote/forget).
 *
 * <p>The String ↔ {@link PeerAddress} bridge is per-snapshot: each live peer string is assigned a
 * unique synthetic address (the governor's typed identity), and {@link Decision#peers} reverse-maps
 * the action's addresses back to the live strings for logging. Since the shadow output is only
 * logged, the synthetic identity need only be unique + reversible within a cycle.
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
   * @param localRoots the configured root/seed peers ({@code --peers}) — never demoted/forgotten
   * @param tipBlockNo each connected peer's current candidate-tip block number (freshness signal)
   * @param rttNanos each peer's smoothed (EWMA) KeepAlive RTT in nanoseconds (latency signal)
   * @param lastServedMillis wall-clock millis each peer last delivered an adopted run (recency)
   */
  public record Snapshot(
      Set<String> desired,
      Set<String> connected,
      Set<String> localRoots,
      Map<String, Long> tipBlockNo,
      Map<String, Double> rttNanos,
      Map<String, Long> lastServedMillis) {

    public Snapshot {
      desired = Set.copyOf(desired);
      connected = Set.copyOf(connected);
      localRoots = Set.copyOf(localRoots);
      tipBlockNo = Map.copyOf(tipBlockNo);
      rttNanos = Map.copyOf(rttNanos);
      lastServedMillis = Map.copyOf(lastServedMillis);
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
                    case PeerSelectionAction.PromoteCold p ->
                        "promote-cold " + peers(p.peers());
                    case PeerSelectionAction.PromoteWarm p ->
                        "promote-warm " + peers(p.peers());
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
   * Compute the governor's would-be action for this live snapshot. Pure and total over any sane
   * snapshot (an empty snapshot is quiescent, never a throw) so the caller's shadow block can rely
   * on it; the loop still wraps the whole call in a swallow-everything guard for defence in depth.
   */
  public static Decision shadow(Snapshot s, PeerSelectionTargets targets) {
    // Per-snapshot String ↔ PeerAddress bridge over the union of every peer mentioned, in a stable
    // order (desired first, then any extra connected) so the synthetic addresses — and thus the
    // policy's stable tiebreak — are deterministic.
    Map<String, PeerAddress> forward = new LinkedHashMap<>();
    Map<PeerAddress, String> reverse = new LinkedHashMap<>();
    assignAll(s.desired(), forward, reverse);
    assignAll(s.connected(), forward, reverse);
    assignAll(s.localRoots(), forward, reverse);

    PeerSelectionState state = mapState(s, forward);
    PeerMetrics metrics = metrics(s, forward);
    Optional<PeerSelectionAction> action =
        PeerSelectionGovernor.decide(state, targets, PeerSelectionPolicy.byQuality(metrics));
    return new Decision(action, state, reverse);
  }

  /**
   * Build the governor state from the live snapshot per the class-doc mapping. {@code active =
   * established = connected}; {@code known = desired ∪ connected}; {@code localRoots = roots ∩
   * known}; {@code inProgress} = the start (promoteCold) / stop (demoteWarm) delta this cycle.
   */
  static PeerSelectionState mapState(Snapshot s, Map<String, PeerAddress> forward) {
    Set<PeerAddress> connected = addrs(s.connected(), forward);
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
    return new PeerSelectionState(known, connected, connected, localRoots, inProgress);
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
      long lag = (tip == null) ? MAX_TRACKED_LAG : Math.min(MAX_TRACKED_LAG, Math.max(0, bestTip - tip));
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

  /** Assign a fresh synthetic address to each not-yet-seen peer string (stable insertion order). */
  private static void assignAll(
      Set<String> peers, Map<String, PeerAddress> forward, Map<PeerAddress, String> reverse) {
    for (String p : peers) {
      if (!forward.containsKey(p)) {
        PeerAddress a = synthetic(forward.size());
        forward.put(p, a);
        reverse.put(a, p);
      }
    }
  }

  /** Map a set of peer strings to their assigned synthetic addresses (insertion-ordered). */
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
   * The {@code n}-th synthetic address: a unique IPv4 in the {@code 10.0.0.0/8} block (TEST-NET-ish
   * private space; never connected to — the shadow only logs). Unique for distinct {@code n}, so
   * distinct live peers get distinct governor identities within a snapshot.
   */
  private static PeerAddress synthetic(int n) {
    return new PeerAddress.Ipv4(0x0A000000L + (n & 0x00FF_FFFF), 0);
  }
}
