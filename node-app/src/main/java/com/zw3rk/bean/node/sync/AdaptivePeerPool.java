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
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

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

  private final Set<P> pool = ConcurrentHashMap.newKeySet();

  public AdaptivePeerPool(Collection<P> initial) {
    pool.addAll(initial);
  }

  /** A snapshot of the current candidate peers. */
  public List<P> candidates() {
    return List.copyOf(pool);
  }

  public int size() {
    return pool.size();
  }

  /** Add newcomers (PeerSharing refill); returns how many were genuinely new. */
  public int add(Collection<P> newcomers) {
    int before = pool.size();
    pool.addAll(newcomers);
    return pool.size() - before;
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
    List<P> snapshot = candidates();
    double best =
        snapshot.stream()
            .filter(p -> scoreboard.stats(p).map(s -> s.samples() >= minSamples).orElse(false))
            .mapToDouble(scoreboard::score)
            .max()
            .orElse(0.0);
    double threshold = dropFraction * best;
    List<P> droppable =
        snapshot.stream()
            .filter(
                p ->
                    scoreboard
                        .stats(p)
                        .map(
                            s -> {
                              boolean slow =
                                  s.samples() >= minSamples && scoreboard.score(p) < threshold;
                              boolean stalled = s.failures() >= stalledFailures;
                              return slow || stalled;
                            })
                        .orElse(false)) // no stats ⇒ un-auditioned ⇒ never drop
            .sorted(Comparator.comparingDouble(scoreboard::score)) // worst first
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
