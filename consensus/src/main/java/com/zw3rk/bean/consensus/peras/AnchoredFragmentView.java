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
package com.zw3rk.bean.consensus.peras;

import com.zw3rk.bean.consensus.SelectView;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * An anchored chain fragment as weighted selection sees it: an anchor point (the intersection
 * with our chain; empty = the genesis/Origin anchor), the blocks after the anchor oldest-first,
 * and the tip's Praos {@link SelectView} (the tiebreaker payload, present iff the fragment is
 * non-empty). This is the Bean analogue of upstream {@code AnchoredFragment}: {@code
 * CandidateFragment} (per-peer, sliding anchor) and our own volatile suffix both project into it.
 *
 * <p>Boosts are always summed over {@link #points()} only — never the anchor (upstream {@code
 * weightBoostOfFragment} excludes the anchor) — and a view is only ever compared after {@link
 * PerasChainOrder#normalizeToCommonAnchor} has re-anchored both sides at their highest common
 * ancestor, so sliding anchors cannot double-count shared blocks or boosts.
 *
 * @param anchor the anchor point, or empty for a genesis-anchored fragment
 * @param points the blocks after the anchor, oldest-first (unmodifiable copy)
 * @param tipView the tip's {@link SelectView}; present iff {@code points} is non-empty
 */
public record AnchoredFragmentView(
    Optional<FragmentPoint> anchor, List<FragmentPoint> points, Optional<SelectView> tipView) {

  public AnchoredFragmentView {
    Objects.requireNonNull(anchor, "anchor");
    Objects.requireNonNull(tipView, "tipView");
    points = List.copyOf(Objects.requireNonNull(points, "points"));
    if (points.isEmpty() != tipView.isEmpty()) {
      throw new IllegalArgumentException(
          "tipView must be present iff points is non-empty (points="
              + points.size()
              + ", tipViewPresent="
              + tipView.isPresent()
              + ")");
    }
    if (!points.isEmpty()) {
      FragmentPoint tip = points.get(points.size() - 1);
      SelectView view = tipView.orElseThrow();
      if (view.blockNo() != tip.blockNo() || view.slot() != tip.slot()) {
        throw new IllegalArgumentException(
            "tipView must describe the last point (tip blockNo/slot "
                + tip.blockNo()
                + "/"
                + tip.slot()
                + " vs view "
                + view.blockNo()
                + "/"
                + view.slot()
                + ")");
      }
    }
  }

  /** A genesis-anchored fragment over {@code points} whose tip view is {@code tipView}. */
  public static AnchoredFragmentView genesisAnchored(
      List<FragmentPoint> points, SelectView tipView) {
    return new AnchoredFragmentView(Optional.empty(), points, Optional.of(Objects.requireNonNull(tipView)));
  }

  /** A fragment anchored at {@code anchor} over {@code points} whose tip view is {@code tipView}. */
  public static AnchoredFragmentView anchoredAt(
      FragmentPoint anchor, List<FragmentPoint> points, SelectView tipView) {
    return new AnchoredFragmentView(
        Optional.of(Objects.requireNonNull(anchor)), points, Optional.of(Objects.requireNonNull(tipView)));
  }

  /** The empty fragment at {@code anchor} (no blocks after it). */
  public static AnchoredFragmentView emptyAt(Optional<FragmentPoint> anchor) {
    return new AnchoredFragmentView(anchor, List.of(), Optional.empty());
  }

  public boolean isEmpty() {
    return points.isEmpty();
  }

  /** The full point sequence including the anchor (anchor first; genesis anchor adds nothing). */
  public List<FragmentPoint> fullSequence() {
    if (anchor.isEmpty()) {
      return points;
    }
    java.util.ArrayList<FragmentPoint> seq = new java.util.ArrayList<>(points.size() + 1);
    seq.add(anchor.orElseThrow());
    seq.addAll(points);
    return List.copyOf(seq);
  }

  /** The anchor's block number, or {@code -1} for the genesis anchor. */
  public long anchorBlockNo() {
    return anchor.map(FragmentPoint::blockNo).orElse(-1L);
  }
}
