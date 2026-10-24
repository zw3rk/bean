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

import java.util.Collection;
import java.util.Comparator;
import java.util.Optional;
import java.util.function.ToIntFunction;

/**
 * Turbo adaptive peer selection (turbo-p2p #3/#4/#5, {@code lode/plan/turbo-p2p-sync.md}). Reads
 * the {@link PeerScoreboard} (fetch-throughput grading) to drive two decisions for the from-genesis
 * fetch pool:
 *
 * <ul>
 *   <li>{@link #next} — which peer a free slot should connect to: <b>audition</b> un-scored peers
 *       first (explore — a newcomer might be our fastest server), then <b>exploit</b> the fastest.
 *       A peer is available only while its connection count is below {@code maxPerPeer}, so a fast
 *       peer can take <b>several</b> connections — <em>concurrency sizing</em>, the achievable
 *       "deeper fetches" (#3): BlockFetch streams one batch per connection
 *       (Idle→Busy→Streaming→Idle), so multiple parallel single-range connections to a fast server
 *       fill its bandwidth-delay product where a single RTT-bound connection cannot.
 *   <li>{@link #upgradeFor} — drop-slow that <b>cannot churn</b> (#5): the fastest free peer that
 *       is <em>clearly</em> faster (≥ {@code minRatio}×) than a slot's current peer, or empty.
 *       Because a move only ever happens to a known-faster peer, eviction is always a strict
 *       upgrade — never a gamble into another slow/unknown peer (the failure mode an earlier
 *       aggressive drop-slow hit: it churned and regressed throughput ~33%).
 * </ul>
 *
 * Stateless and pure over (scoreboard, candidates, connection counts): trivially unit-testable. The
 * live candidate set is the (continuously-refilled) PeerSharing pool and {@code connCount} the live
 * per-peer connection tally, both supplied at call time.
 */
public final class AdaptivePeerSelector<P> {

  private final PeerScoreboard<P> scoreboard;

  public AdaptivePeerSelector(PeerScoreboard<P> scoreboard) {
    this.scoreboard = scoreboard;
  }

  /**
   * The peer a free slot should connect to: an un-auditioned candidate if any (explore), else the
   * fastest candidate (exploit), considering only peers below {@code maxPerPeer} connections. Empty
   * when every candidate is at its connection cap or there are none.
   */
  public Optional<P> next(Collection<P> candidates, ToIntFunction<P> connCount, int maxPerPeer) {
    // Single pass: the first available un-auditioned candidate wins (explore); otherwise the
    // highest-scoring available candidate wins (exploit, ties to the first in encounter order —
    // the same winner the old filter/findFirst/max pipeline picked).
    P best = null;
    double bestScore = 0.0;
    boolean haveBest = false;
    for (P p : candidates) {
      if (connCount.applyAsInt(p) >= maxPerPeer) {
        continue;
      }
      var stats = scoreboard.stats(p);
      if (stats.isEmpty()) {
        return Optional.of(p); // un-auditioned → explore first
      }
      double s = PeerScoreboard.score(stats.get());
      if (!haveBest || s > bestScore) {
        best = p;
        bestScore = s;
        haveBest = true;
      }
    }
    return Optional.ofNullable(best);
  }

  /**
   * The peer a slot on {@code current} should move to: the fastest free candidate (below {@code
   * maxPerPeer}) that has delivered ({@code samples > 0}) and scores both strictly above and at
   * least {@code minRatio}× the current peer — or empty (keep the current peer). Guarantees every
   * drop-slow is a strict upgrade to a proven-faster peer, so it cannot churn into a slow/unknown.
   */
  public Optional<P> upgradeFor(
      P current,
      Collection<P> candidates,
      ToIntFunction<P> connCount,
      int maxPerPeer,
      double minRatio) {
    double cur = scoreboard.score(current);
    return candidates.stream()
        .filter(p -> !p.equals(current))
        .filter(p -> connCount.applyAsInt(p) < maxPerPeer)
        .filter(p -> scoreboard.stats(p).map(s -> s.samples() > 0).orElse(false))
        .max(Comparator.comparingDouble(scoreboard::score))
        .filter(b -> scoreboard.score(b) > cur && scoreboard.score(b) >= minRatio * cur);
  }
}
