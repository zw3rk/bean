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
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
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
    AtomicReference<List<String>> prev = new AtomicReference<>(List.of());
    return () -> {
      List<String> fresh = base.get();
      List<String> previous = prev.get();
      long now = System.currentTimeMillis();
      LinkedHashSet<String> result = new LinkedHashSet<>();
      if (!previous.isEmpty()) {
        int keep = Math.max(0, (int) Math.round(target * (1.0 - frac)));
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
      List<String> out = new ArrayList<>(result);
      prev.set(out);
      return out;
    };
  }
}
