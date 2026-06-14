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
package com.zw3rk.bean.consensus;

import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Stage E2: chain selection across many peers — pick the best of {our chain} ∪ {all peers'
 * candidate tips} by folding the Praos {@link ChainOrder} (mirrors how ouroboros-consensus filters
 * and folds candidates against the current chain; see lode/research/consensus/chain-selection.md
 * §6).
 *
 * <p>The fold starts with our chain as the incumbent and replaces it with any candidate the {@link
 * ChainOrder} strictly prefers; the surviving incumbent is the chain to adopt. Because the Praos
 * order is non-transitive in the restricted-VRF window, the fold visits peers in a deterministic
 * (sorted) order so the winner is reproducible — and the strictly-longest candidate, the common
 * case, wins regardless of order.
 */
public final class MultiPeerSelection {

  private final ChainOrder order;

  public MultiPeerSelection(ChainOrder order) {
    this.order = order;
  }

  /**
   * The peer whose candidate tip is preferred over our chain and every other peer's, or empty when
   * our chain remains preferred. {@code candidateTips} maps a peer id to that peer's candidate tip.
   */
  public Optional<String> bestPeer(SelectView ourTip, Map<String, SelectView> candidateTips) {
    SelectView incumbent = ourTip;
    String winner = null;
    // Sorted iteration: a deterministic winner under the non-transitive restricted-VRF order.
    for (Map.Entry<String, SelectView> e : new TreeMap<>(candidateTips).entrySet()) {
      if (order.preferCandidate(incumbent, e.getValue())) {
        incumbent = e.getValue();
        winner = e.getKey();
      }
    }
    return Optional.ofNullable(winner);
  }
}
