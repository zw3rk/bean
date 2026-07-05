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

import com.zw3rk.bean.network.protocols.peerselection.Churn;
import com.zw3rk.bean.network.protocols.peerselection.ChurnCadence;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;

/**
 * Wraps a peer sampler so the follow set is <b>sticky</b>: most peers persist across reconciles
 * instead of the whole set being re-rolled each cycle. The full re-roll maximised eclipse
 * resistance but kept the peer set perpetually cold — a freshly-connected peer is not yet "hot"
 * (promoted to actively pull our chain), so at the moment we forge a block there were few hot peers
 * to diffuse it to. The orphan RCA (#60) saw a forged block get 0 pulls and lose a height race for
 * exactly this reason.
 *
 * <p>Each cycle it retains the most-recently-held {@code (1 − churnFraction)} of the set and tops
 * up the rest from a fresh sample. Retaining the <em>most recent</em> (dropping the oldest) bounds
 * how long any single peer — including one that has since died — lingers to ~{@code
 * 1/churnFraction} cycles, while giving the bulk of the set the multi-cycle stability that lets
 * peers become hot. Some churn remains for eclipse resistance and to pick up newly-registered
 * relays.
 */
public final class StickyPeers {

  private StickyPeers() {}

  /**
   * @param base the underlying (re-rolling) sampler
   * @param target the desired follow-set size
   * @param churnFraction fraction of the set replaced each cycle (0 = fully sticky, 1 = full
   *     re-roll, i.e. the prior behaviour)
   */
  public static Supplier<List<String>> wrap(
      Supplier<List<String>> base, int target, double churnFraction) {
    // No delivery signal ⇒ pure recency-of-addition (FIFO): drop the oldest-held peers.
    return wrap(base, target, churnFraction, p -> Long.MIN_VALUE, 0L);
  }

  /**
   * As {@link #wrap(Supplier, int, double)} but <b>delivery-ranked (#76)</b>: peers that served us
   * the tip within {@code hotWindowMillis} are protected from churn, regardless of how long they
   * have been held. Plain FIFO churned by recency-of-addition, so a peer that had been feeding us
   * the tip for a while drifted to the head and was dropped at the worst moment — the lag-sawtooth
   * / 0-pull-orphan cause (see lode/plan/peer-stickiness-by-delivery.md). Here each reconcile
   * floats the <em>hot</em> peers (those with {@code now − servedAtMillis &lt; hotWindowMillis}) to
   * the kept tail and drops the cold ones first; among the hot, the most-recently-served are kept
   * last. A peer with no delivery stamp ({@code Long.MIN_VALUE}) is treated as cold and falls back
   * to the unchanged FIFO ordering, which gives a freshly-added peer its grace cycle. The churn
   * fraction is unchanged — only <em>which</em> peers are dropped changes (the cold, not merely the
   * oldest).
   *
   * @param servedAtMillis last wall-clock millis this peer served us the tip ({@code MIN_VALUE} if
   *     never / unknown)
   * @param hotWindowMillis how recently a peer must have served to be protected
   */
  public static Supplier<List<String>> wrap(
      Supplier<List<String>> base,
      int target,
      double churnFraction,
      ToLongFunction<String> servedAtMillis,
      long hotWindowMillis) {
    double frac = Math.max(0.0, Math.min(1.0, churnFraction));
    // A fixed keep count derived from the churn fraction — the pre-#144 behaviour: this fraction is
    // re-rolled on EVERY call, so the follow set churns on whatever cadence the caller polls at.
    int keepCount = (int) Math.round(target * (1.0 - frac));
    AtomicReference<List<String>> prev = new AtomicReference<>(List.of());
    return () -> {
      List<String> out =
          churnStep(
              prev.get(),
              base.get(),
              target,
              keepCount,
              servedAtMillis,
              hotWindowMillis,
              System.currentTimeMillis());
      prev.set(out);
      return out;
    };
  }

  /**
   * <b>#144 follow stability — cadence-gated churn.</b> Like {@link #wrap(Supplier, int, double,
   * ToLongFunction, long)} but the proactive churn fires <em>only on the slow reference
   * cadence</em> ({@link ChurnCadence}: deadline {@code 3300 s + jitter} / bulk {@code 900 s +
   * jitter}) instead of re-rolling a fixed fraction on every poll. Between cadence ticks the
   * connected set is fully sticky — no healthy peer is proactively dropped; on a tick it rotates
   * out the reference {@code 20 %-decrease-floored-at-1} amount, coldest
   * (least-recently-delivering) first.
   *
   * <p><b>Retention is seeded from the live connected set</b> ({@code liveSet}), not this wrapper's
   * own last proposal: a peer the {@link PeerHealth} fast path has evicted is no longer connected,
   * so it drops out of the retained base and its slot is refilled from {@code fresh} on the very
   * next poll. That keeps DEAD-peer eviction latency unchanged (the health monitor still closes the
   * session fast) while ensuring a dead peer never lingers in the proposed set holding a slot that
   * a healthy peer could take. A peer proposed-but-not-yet-connected keeps its slot via the {@code
   * fresh} top-up (the ledger sampler keeps offering it) until it connects.
   *
   * <p><b>Fail-safe on a tiny set (leios's ~1 upstream).</b> The per-tick drop is floored so at
   * least one connected peer is always kept: {@code keepCount = max(1, decreaseWithMin(1,
   * target))}. On a single-upstream net the proactive churn is therefore a no-op — it never drops
   * the only peer, so it cannot strand the follow (the never-strand guarantee stays with {@link
   * PeerHealth}).
   *
   * @param base the underlying ledger-peer sampler (the fresh candidate pool)
   * @param target the desired follow-set size
   * @param cadence the slow churn cadence gate (drives WHEN a proactive rotation happens)
   * @param liveSet the peers currently connected/delivering (the retention base)
   * @param servedAtMillis last wall-clock millis a peer delivered us the tip ({@code MIN_VALUE} if
   *     never / unknown) — the peers actually serving the tip are protected from the rotation
   * @param hotWindowMillis how recently a peer must have served to be protected
   * @param nowMillis the wall-clock source (millis)
   */
  public static Supplier<List<String>> cadenced(
      Supplier<List<String>> base,
      int target,
      ChurnCadence cadence,
      Supplier<Set<String>> liveSet,
      ToLongFunction<String> servedAtMillis,
      long hotWindowMillis,
      LongSupplier nowMillis) {
    AtomicReference<List<String>> prev = new AtomicReference<>(List.of());
    return () -> {
      List<String> fresh = base.get();
      Set<String> live = liveSet.get();
      // Retention base = peers ACTUALLY connected right now, ordered by the last proposal so a
      // fresh
      // peer keeps its position; a health-evicted (no-longer-connected) peer drops out and frees
      // its
      // slot for the fresh top-up below (DEAD peers never linger; eviction latency is unchanged).
      List<String> retained = new ArrayList<>();
      for (String p : prev.get()) {
        if (live.contains(p) && !retained.contains(p)) {
          retained.add(p); // keep the prior (proposal) order for still-connected peers
        }
      }
      for (String p : live) {
        if (!retained.contains(p)) {
          retained.add(p); // + any newly-connected peer not seen in the prior proposal
        }
      }
      // Proactive rotation fires ONLY on the slow reference cadence. Between ticks keepCount=target
      // ⇒ keep every connected peer (fully sticky, just refill freed slots). On a tick, drop the
      // reference 20 %-decrease amount, cold-first — but never below 1 kept (the leios fail-safe).
      int keepCount = cadence.churnDue() ? Math.max(1, Churn.decreaseWithMin(1, target)) : target;
      List<String> out =
          churnStep(
              retained,
              fresh,
              target,
              keepCount,
              servedAtMillis,
              hotWindowMillis,
              nowMillis.getAsLong());
      prev.set(out);
      return out;
    };
  }

  /**
   * One churn step (pure): keep at most {@code keepCount} of {@code previous}, protecting the peers
   * that delivered the tip within {@code hotWindowMillis} (floated to the kept tail) and dropping
   * the cold ones first, then top up to {@code target} from {@code fresh} (deduped). Returns a new
   * list; mutates nothing. {@code keepCount == target} ⇒ fully sticky (keep all of {@code
   * previous}, just top up); {@code keepCount == 0} ⇒ a full re-roll from {@code fresh}.
   */
  static List<String> churnStep(
      List<String> previous,
      List<String> fresh,
      int target,
      int keepCount,
      ToLongFunction<String> servedAtMillis,
      long hotWindowMillis,
      long now) {
    LinkedHashSet<String> result = new LinkedHashSet<>();
    if (!previous.isEmpty()) {
      int keep = Math.max(0, Math.min(target, keepCount));
      // Partition: hot = served within the window (protected), cold = everything else (FIFO).
      List<String> cold = new ArrayList<>();
      List<String> hot = new ArrayList<>();
      for (String p : previous) {
        long s = servedAtMillis.applyAsLong(p);
        if (s != Long.MIN_VALUE && now - s < hotWindowMillis) {
          hot.add(p);
        } else {
          cold.add(p); // keeps the original (FIFO) order; never-served peers land here too
        }
      }
      hot.sort(Comparator.comparingLong(servedAtMillis)); // ascending: most-recent at the tail
      // Reorder so cold is at the head (dropped first) and hot at the tail (kept), then take the
      // most-recent `keep`.
      List<String> ordered = new ArrayList<>(previous.size());
      ordered.addAll(cold);
      ordered.addAll(hot);
      int from = Math.max(0, ordered.size() - keep);
      for (int i = from; i < ordered.size(); i++) {
        result.add(ordered.get(i));
      }
    }
    for (String p : fresh) { // top up to `target` with fresh peers (new blood at the tail)
      if (result.size() >= target) {
        break;
      }
      result.add(p);
    }
    return new ArrayList<>(result);
  }
}
