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
package com.zw3rk.bean.node.sync;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.ToDoubleFunction;

/**
 * Turbo adaptive peer pool (turbo-p2p #5, {@code lode/plan/turbo-p2p-sync.md}): the mutable set of
 * candidate peers the fetch pool draws from, curated periodically (every ~30–60 s by a background
 * manager) to converge on the fastest servers — <b>drop the slow tail + stalled peers</b> and
 * <b>add (audition) fast newcomers from PeerSharing</b>.
 *
 * <p>Curation is deliberately gentle so it cannot reproduce the earlier per-fetch eviction
 * regression: it removes peers from <em>candidacy</em> only (new connections stop choosing them; a
 * live connection runs until it naturally drops), honours a {@code minKeep} floor (never starves
 * the workers), never drops an un-auditioned newcomer (no stats yet — it deserves a try), and runs
 * infrequently on a small tail rather than on every fetch.
 *
 * <p>Thread-safe (a {@link ConcurrentHashMap}-backed set); generic over the peer key {@code P} so
 * it carries no networking dependency and is unit-testable in isolation.
 */
public final class AdaptivePeerPool<P> {

  /**
   * Hard cap on candidacy (P-MED-02). PeerSharing replies carry up to 255 addresses each and the
   * refill loop harvests them continuously, so without a bound an adversarial peer could grow the
   * candidate set — and the memory + curation work behind it — without limit ({@link #curate} only
   * drops peers AFTER they accumulate {@code minSamples} scores, so unscored flooding outruns it).
   * Once the pool is full, {@link #add} rejects further newcomers instead of evicting: every peer
   * already in the pool (scored or mid-audition) is retained, and curation stays the only path that
   * removes candidates and frees slots. 512 comfortably exceeds the fetch fan-out and the {@code
   * POOL_REFILL_TARGET}-sized refills while bounding a hostile flood.
   */
  public static final int MAX_CANDIDATES = 512;

  // Insertion-ordered, so the peer the operator lists first is the first the cold-start header
  // stream tries (a hash-ordered set made that choice arbitrary, and a test of "the header peer is
  // on a fork" impossible to pin). Guarded by itself; every operation is a short critical section.
  private final Set<P> pool = Collections.synchronizedSet(new LinkedHashSet<>());

  public AdaptivePeerPool(Collection<P> initial) {
    pool.addAll(initial);
  }

  /** A snapshot of the current candidate peers. */
  public List<P> candidates() {
    synchronized (pool) {
      return List.copyOf(pool);
    }
  }

  public int size() {
    return pool.size();
  }

  /**
   * Add newcomers (PeerSharing refill); returns how many were genuinely new. Once the pool holds
   * {@link #MAX_CANDIDATES} peers, further newcomers are rejected — never evicting an existing
   * scored or auditioning candidate (P-MED-02); {@link #curate} frees slots again. The size check
   * is per-element and unsynchronised, so concurrent adders can overshoot the cap by at most their
   * thread count — a bound, not an exact ceiling, which is all the flood defence needs.
   */
  public int add(Collection<P> newcomers) {
    int added = 0;
    for (P p : newcomers) {
      if (pool.size() >= MAX_CANDIDATES) {
        break; // full — reject the remaining newcomers rather than evict anyone (P-MED-02)
      }
      if (pool.add(p)) {
        added++;
      }
    }
    return added;
  }

  /**
   * Drop the slow tail + stalled peers from candidacy and return what was dropped. A peer is
   * droppable if it has delivered enough samples and scores below {@code dropFraction} × the best
   * deliverer (slow tail), <b>or</b> has accumulated at least {@code stalledFailures} failures
   * (stalled). Un-auditioned peers (no stats at all) are never dropped, and at least {@code
   * minKeep} peers are always retained — dropping worst-first up to that floor.
   */
  public List<P> curate(
      PeerScoreboard<P> scoreboard,
      double dropFraction,
      int minSamples,
      long stalledFailures,
      int minKeep) {
    return curate(
        scoreboard::score, scoreboard::stats, dropFraction, minSamples, stalledFailures, minKeep);
  }

  /** As above over a score function and stats lookup (injectable so tests can make them live). */
  List<P> curate(
      ToDoubleFunction<P> scoreOf,
      Function<P, Optional<PeerScoreboard.Stats>> statsOf,
      double dropFraction,
      int minSamples,
      long stalledFailures,
      int minKeep) {
    List<P> snapshot = candidates();
    // ZD98: freeze every score once. The scoreboard is live (fetch workers record into it), so a
    // sort that re-read it per comparison could see an inconsistent order and make TimSort throw
    // "Comparison method violates its general contract", killing the curator thread.
    Map<P, Double> score = new HashMap<>();
    for (P p : snapshot) {
      score.put(p, scoreOf.applyAsDouble(p));
    }
    double best =
        snapshot.stream()
            .filter(p -> statsOf.apply(p).map(s -> s.samples() >= minSamples).orElse(false))
            .mapToDouble(score::get)
            .max()
            .orElse(0.0);
    double threshold = dropFraction * best;
    List<P> droppable =
        snapshot.stream()
            .filter(
                p ->
                    statsOf
                        .apply(p)
                        .map(
                            s -> {
                              boolean slow = s.samples() >= minSamples && score.get(p) < threshold;
                              boolean stalled = s.failures() >= stalledFailures;
                              return slow || stalled;
                            })
                        .orElse(false)) // no stats ⇒ un-auditioned ⇒ never drop
            .sorted(Comparator.comparingDouble(score::get)) // worst first, on the frozen scores
            .toList();
    List<P> dropped = new ArrayList<>();
    for (P p : droppable) {
      if (pool.size() <= minKeep) {
        break; // floor — never starve the workers
      }
      if (pool.remove(p)) {
        dropped.add(p);
      }
    }
    return dropped;
  }
}
