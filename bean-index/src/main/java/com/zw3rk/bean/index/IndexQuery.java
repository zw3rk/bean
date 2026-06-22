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
package com.zw3rk.bean.index;

import com.zw3rk.bean.ledger.conway.AssetId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * The read side of the index (ADR-0011, Tier&nbsp;1 query layer): resolve a {@link Pattern} to its
 * candidate matches via the index's secondary keys, apply a {@link MatchFilter} (spentness + slot
 * ranges), and order the result. This is the engine the Kupo {@code /matches}, the UtxoRPC {@code
 * SearchUtxos}, and the rich entity API all sit on top of.
 *
 * <p>Stateless over the index: every query reads the current index snapshot, so callers serialise
 * queries against ingest (the index is single-writer).
 */
public final class IndexQuery {

  private final QueryIndex index;

  public IndexQuery(QueryIndex index) {
    this.index = Objects.requireNonNull(index, "index");
  }

  /** Matches selected by {@code pattern}, filtered by {@code filter}, ordered per the filter. */
  public List<Match> query(Pattern pattern, MatchFilter filter) {
    Objects.requireNonNull(pattern, "pattern");
    Objects.requireNonNull(filter, "filter");

    List<Match> candidates = resolve(pattern);
    List<Match> out = new ArrayList<>(candidates.size());
    for (Match m : candidates) {
      if (filter.accepts(m)) {
        out.add(m);
      }
    }
    out.sort(
        filter.order() == MatchFilter.Order.MOST_RECENT_FIRST ? MOST_RECENT_FIRST : OLDEST_FIRST);
    return out;
  }

  /** Convenience: a pattern with the default (everything, oldest-first) filter. */
  public List<Match> query(Pattern pattern) {
    return query(pattern, MatchFilter.ALL);
  }

  private List<Match> resolve(Pattern pattern) {
    return switch (pattern) {
      case Pattern.Any ignored -> index.allMatches();
      case Pattern.Address a -> index.matchesByAddress(a.address());
      case Pattern.Payment p -> index.matchesByPaymentCredential(p.credential());
      case Pattern.Stake s -> index.matchesByStakeCredential(s.credential());
      case Pattern.Asset a ->
          a.isWholePolicy()
              ? index.matchesByPolicy(a.policyId())
              : index.matchesByAsset(new AssetId(a.policyId(), a.assetName()));
      case Pattern.OutputReference o -> index.getMatch(o.ref()).map(List::of).orElseGet(List::of);
    };
  }

  private static final Comparator<Match> OLDEST_FIRST =
      Comparator.comparing(Match::createdAt).thenComparing(Match::ref);
  private static final Comparator<Match> MOST_RECENT_FIRST = OLDEST_FIRST.reversed();
}
