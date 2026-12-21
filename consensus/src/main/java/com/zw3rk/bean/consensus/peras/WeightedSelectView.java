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
import java.util.Objects;

/**
 * Bean's port of upstream {@code WeightedSelectView} ({@code Peras/SelectView.hs}): the tip's
 * {@code blockNo}, the fragment's total Peras boost relative to its anchor, and the Praos
 * tiebreaker view of the tip. {@link #totalWeight()} is {@code blockNo + weightBoost} (the {@code
 * Sum Word64} sum); ordering compares total weight first, then the tiebreaker — exactly upstream's
 * {@code Ord} instance. Only meaningful for fragments sharing a common anchor (callers normalize
 * via {@link PerasChainOrder#normalizeToCommonAnchor} first).
 *
 * @param tipBlockNo the tip's block number
 * @param weightBoost summed boosts over the fragment's points (excluding the anchor)
 * @param tiebreaker the tip's Praos {@link SelectView}
 */
public record WeightedSelectView(long tipBlockNo, long weightBoost, SelectView tiebreaker) {

  public WeightedSelectView {
    Objects.requireNonNull(tiebreaker, "tiebreaker");
    if (tipBlockNo < 0) {
      throw new IllegalArgumentException("tipBlockNo must be non-negative, got " + tipBlockNo);
    }
    if (weightBoost < 0) {
      throw new IllegalArgumentException("weightBoost must be non-negative, got " + weightBoost);
    }
    if (tiebreaker.blockNo() != tipBlockNo) {
      throw new IllegalArgumentException(
          "tipBlockNo must equal tiebreaker.blockNo ("
              + tipBlockNo
              + " vs "
              + tiebreaker.blockNo()
              + ")");
    }
  }

  /** {@code blockNo + boost}, saturating at {@link Long#MAX_VALUE} (never wrapping negative). */
  public long totalWeight() {
    return PerasWeightSnapshot.saturatingAdd(tipBlockNo, weightBoost);
  }

  /** Saturating addition helper (delegates to {@link PerasWeightSnapshot#saturatingAdd}). */
  public static long saturatingAdd(long a, long b) {
    return PerasWeightSnapshot.saturatingAdd(a, b);
  }

  /** Unsigned total-weight comparison: negative iff this view is lighter than {@code other}. */
  public int compareTotalWeightTo(WeightedSelectView other) {
    return Long.compareUnsigned(totalWeight(), other.totalWeight());
  }

  /**
   * Project a (normalized, common-anchor) fragment into its weighted view under {@code snapshot}:
   * {@code weightBoostOfFragment} over the fragment's points, tip block number and Praos tiebreaker
   * from the tip. Empty fragment ⇒ empty (upstream {@code EmptyFragment}; see {@code
   * WithEmptyFragment} — non-empty always beats empty).
   */
  public static java.util.Optional<WeightedSelectView> of(
      PerasWeightSnapshot snapshot, AnchoredFragmentView fragment) {
    Objects.requireNonNull(snapshot, "snapshot");
    Objects.requireNonNull(fragment, "fragment");
    if (fragment.isEmpty()) {
      return java.util.Optional.empty();
    }
    long boost = 0L;
    if (!snapshot.isEmpty()) {
      for (FragmentPoint point : fragment.points()) {
        boost =
            PerasWeightSnapshot.saturatingAdd(boost, snapshot.weightOf(point.slot(), point.hash()));
      }
    }
    FragmentPoint tip = fragment.points().get(fragment.points().size() - 1);
    return java.util.Optional.of(
        new WeightedSelectView(tip.blockNo(), boost, fragment.tipView().orElseThrow()));
  }
}
