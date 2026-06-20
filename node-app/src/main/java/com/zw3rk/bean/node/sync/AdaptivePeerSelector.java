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
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Turbo adaptive peer selection (turbo-p2p #4/#5, {@code lode/plan/turbo-p2p-sync.md}). Reads the
 * {@link PeerScoreboard} to answer two questions for the from-genesis fetch pool:
 *
 * <ul>
 *   <li>{@link #next} — which peer should a free fetch slot (re)connect to? <b>Audition</b>
 *       un-scored peers first (explore — a newcomer might be the fastest server we have), then
 *       <b>exploit</b> the highest-scoring known peer. Peers already in use are excluded so the N
 *       slots spread across distinct servers.
 *   <li>{@link #evictionCandidates} — which connected peers are the slow tail worth dropping (so a
 *       slot can re-audition a faster one)? Only peers that have actually delivered are eligible; a
 *       newcomer is never evicted before its audition.
 * </ul>
 *
 * Stateless and pure over (scoreboard, candidates, in-use): trivially unit-testable, and the live
 * candidate set is supplied by the (continuously-refilled) PeerSharing pool at call time.
 */
public final class AdaptivePeerSelector<P> {

  private final PeerScoreboard<P> scoreboard;

  public AdaptivePeerSelector(PeerScoreboard<P> scoreboard) {
    this.scoreboard = scoreboard;
  }

  /**
   * The peer a free slot should connect to: an un-auditioned candidate if any (exploration), else
   * the fastest free candidate (exploitation); empty when every candidate is in use or there are
   * none. Candidate iteration order breaks ties for the audition pick (stable, caller-controlled).
   */
  public Optional<P> next(Collection<P> candidates, Collection<P> inUse) {
    Set<P> busy = inUse instanceof Set<P> s ? s : new HashSet<>(inUse);
    List<P> available = candidates.stream().filter(p -> !busy.contains(p)).toList();
    if (available.isEmpty()) {
      return Optional.empty();
    }
    return available.stream()
        .filter(p -> scoreboard.stats(p).isEmpty()) // un-auditioned → explore first
        .findFirst()
        .or(
            () ->
                available.stream()
                    .max(Comparator.comparingDouble(scoreboard::score))); // else fastest
  }

  /**
   * The connected candidates worth evicting: peers that have delivered at least one fetch ({@code
   * samples > 0}) whose score is below {@code fraction} of the best delivering peer's score.
   * Un-auditioned peers (no samples) are never evicted — they deserve a try first.
   */
  public List<P> evictionCandidates(Collection<P> candidates, double fraction) {
    List<P> scored =
        candidates.stream()
            .filter(p -> scoreboard.stats(p).map(s -> s.samples() > 0).orElse(false))
            .toList();
    if (scored.isEmpty()) {
      return List.of();
    }
    double best = scored.stream().mapToDouble(scoreboard::score).max().orElse(0.0);
    double threshold = fraction * best;
    return scored.stream().filter(p -> scoreboard.score(p) < threshold).toList();
  }
}
