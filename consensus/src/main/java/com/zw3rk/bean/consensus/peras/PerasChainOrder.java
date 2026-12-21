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

import com.zw3rk.bean.consensus.ChainOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Weighted (Peras) chain selection over anchored fragments — Bean's port of upstream {@code
 * WeightedSelectView}'s {@code ChainOrder} instance plus {@code preferAnchoredCandidate}'s
 * intersect-then-compare discipline ({@code Util/AnchoredFragment.hs}).
 *
 * <p><b>Order.</b> {@link #preferCandidate(WeightedSelectView, WeightedSelectView)} compares {@link
 * WeightedSelectView#totalWeight()} ({@code blockNo + boost}) first: strictly heavier wins;
 * strictly lighter never switches; <b>equal total weight defers to the legacy Praos tiebreaker</b>
 * ({@link ChainOrder#preferCandidate} on the tip views — same-slot opcert, then the flavor's VRF
 * window). With an empty snapshot every boost is zero, total weights are the block numbers, and the
 * comparison reduces <em>exactly</em> to the legacy order — the property the P2 fuzz test pins.
 *
 * <p><b>Common-anchor normalization (Bean-specific).</b> {@code VolatileDb} is linear and each
 * peer's {@code CandidateFragment} slides its own anchor, so raw fragments rarely share an anchor.
 * {@link #normalizeToCommonAnchor} finds the highest common ancestor (the latest point present in
 * both full sequences; genesis when both are genesis-anchored; <em>disjoint</em> otherwise — the
 * caller must splice an immutable-tip prefix via {@link #splicePrefix} or refuse) and returns both
 * diverging suffixes anchored there. Boosts are then summed over suffixes only, so shared
 * blocks/boosts are never double-counted and a later-anchored fragment is not starved of boosts on
 * the shared prefix's tail (the suffixes, not the raw fragments, are compared).
 *
 * <p><b>Length-based {@code k} (CON-22).</b> {@link #evaluate} refuses a candidate whose rollback
 * of our suffix exceeds {@code k} <em>blocks</em> — length, never weight. Upstream's weight-based
 * {@code takeVolatileSuffix}/{@code forksAtMostKWeight} is deliberately NOT ported: Bean keeps
 * strictly length-based {@code k = 2160} immutability, so a massively boosted fork diverging deeper
 * than {@code k} is still refused.
 */
public final class PerasChainOrder {

  /** The outcome of evaluating a candidate fragment against ours. */
  public enum FragmentDecision {
    /** The candidate is strictly preferred (heavier, or equal weight winning the tiebreak). */
    PREFER_CANDIDATE,
    /** Our chain is preferred (lighter candidate, lost tiebreak, or empty candidate suffix). */
    KEEP_OURS,
    /** No common ancestor in the given sequences — splice a prefix or refuse; never prefer. */
    NO_COMMON_ANCHOR,
    /** Adopting the candidate would roll back more than {@code k} blocks (CON-22) — refused. */
    ROLLBACK_TOO_DEEP
  }

  /** Both diverging suffixes after normalization to their highest common ancestor. */
  public record NormalizedPair(
      AnchoredFragmentView oursSuffix, AnchoredFragmentView candidateSuffix) {
    public NormalizedPair {
      Objects.requireNonNull(oursSuffix, "oursSuffix");
      Objects.requireNonNull(candidateSuffix, "candidateSuffix");
    }
  }

  private final ChainOrder legacy;

  public PerasChainOrder(ChainOrder legacy) {
    this.legacy = Objects.requireNonNull(legacy, "legacy");
  }

  /**
   * The legacy Praos order used as the equal-weight tiebreaker (unrestricted flavor for ranking).
   */
  public ChainOrder legacy() {
    return legacy;
  }

  /**
   * Upstream {@code ChainOrder (WeightedSelectView)}: heavier total weight switches; equal weight
   * defers to the Praos tiebreaker ({@link ChainOrder#preferCandidate}); lighter keeps ours.
   */
  public boolean preferCandidate(WeightedSelectView ours, WeightedSelectView cand) {
    int cmp = Long.compareUnsigned(ours.totalWeight(), cand.totalWeight());
    if (cmp < 0) {
      return true;
    }
    if (cmp > 0) {
      return false;
    }
    return legacy.preferCandidate(
        equalHeightCopy(ours.tiebreaker(), ours.tiebreaker().blockNo()),
        equalHeightCopy(cand.tiebreaker(), ours.tiebreaker().blockNo()));
  }

  /**
   * The tiebreaker delegation must skip legacy clause 1 (blockNo) — upstream's {@code
   * TiebreakerView} carries no block number, and at equal TOTAL weight the tips may sit at
   * different heights (boost compensating length). Equalizing the blockNo field routes the legacy
   * comparator straight to its Praos clauses (same-slot opcert, then the VRF window); with an empty
   * snapshot equal totals already imply equal blockNos, so this is the identity there.
   */
  private static com.zw3rk.bean.consensus.SelectView equalHeightCopy(
      com.zw3rk.bean.consensus.SelectView view, long blockNo) {
    if (view.blockNo() == blockNo) {
      return view;
    }
    return new com.zw3rk.bean.consensus.SelectView(
        blockNo, view.slot(), view.issuer(), view.issueNo(), view.tieBreakVRF());
  }

  /**
   * The union variant ({@link ChainOrder#preferCandidateUnion} at equal weight): heavier wins;
   * equal weight defers to the cross-revision VRF union tiebreaker.
   */
  public boolean preferCandidateUnion(WeightedSelectView ours, WeightedSelectView cand) {
    int cmp = Long.compareUnsigned(ours.totalWeight(), cand.totalWeight());
    if (cmp < 0) {
      return true;
    }
    if (cmp > 0) {
      return false;
    }
    return legacy.preferCandidateUnion(
        equalHeightCopy(ours.tiebreaker(), ours.tiebreaker().blockNo()),
        equalHeightCopy(cand.tiebreaker(), ours.tiebreaker().blockNo()));
  }

  /** Total-weight comparison only ({@code -1/0/1} sign via {@link Long#compareUnsigned}). */
  public static int compareTotalWeight(WeightedSelectView a, WeightedSelectView b) {
    return Long.compareUnsigned(a.totalWeight(), b.totalWeight());
  }

  // ============================================================ common-anchor normalization

  /**
   * Normalize two fragments to their highest common ancestor: both returned suffixes are anchored
   * at the intersection point (genesis when both fragments are genesis-anchored and disjoint).
   * Empty when the fragments share no ancestor in the given sequences — the caller must {@link
   * #splicePrefix splice an immutable-tip prefix} onto one side or refuse the candidate; this
   * method never invents a common ancestor.
   */
  public static Optional<NormalizedPair> normalizeToCommonAnchor(
      AnchoredFragmentView ours, AnchoredFragmentView cand) {
    Objects.requireNonNull(ours, "ours");
    Objects.requireNonNull(cand, "cand");
    List<FragmentPoint> oursSeq = ours.fullSequence();
    List<FragmentPoint> candSeq = cand.fullSequence();

    // Index candidate points by (slot, hash); the intersection is the LATEST ours point present
    // in the candidate (highest common ancestor along our chain).
    Map<String, Integer> candIndexByPoint = new HashMap<>();
    for (int j = 0; j < candSeq.size(); j++) {
      candIndexByPoint.put(pointKey(candSeq.get(j)), j);
    }
    int oursAt = -1;
    int candAt = -1;
    for (int i = oursSeq.size() - 1; i >= 0; i--) {
      Integer j = candIndexByPoint.get(pointKey(oursSeq.get(i)));
      if (j != null) {
        oursAt = i;
        candAt = j;
        break;
      }
    }
    if (oursAt < 0) {
      // No shared point. Genesis is a valid common ancestor only when BOTH hang off genesis;
      // otherwise one side forked below the other's window start (disjoint as given).
      if (ours.anchor().isEmpty() && cand.anchor().isEmpty()) {
        Optional<FragmentPoint> genesis = Optional.empty();
        return Optional.of(
            new NormalizedPair(
                suffixView(ours, genesis, oursSeq), suffixView(cand, genesis, candSeq)));
      }
      return Optional.empty();
    }
    Optional<FragmentPoint> intersection = Optional.of(oursSeq.get(oursAt));
    List<FragmentPoint> oursSuffixPoints = oursSeq.subList(oursAt + 1, oursSeq.size());
    List<FragmentPoint> candSuffixPoints = candSeq.subList(candAt + 1, candSeq.size());
    return Optional.of(
        new NormalizedPair(
            suffixView(ours, intersection, oursSuffixPoints),
            suffixView(cand, intersection, candSuffixPoints)));
  }

  private static AnchoredFragmentView suffixView(
      AnchoredFragmentView original,
      Optional<FragmentPoint> anchor,
      List<FragmentPoint> suffixPoints) {
    List<FragmentPoint> copy = List.copyOf(suffixPoints);
    if (copy.isEmpty()) {
      return AnchoredFragmentView.emptyAt(anchor);
    }
    // A non-empty suffix's last point is the original fragment's tip, so its tiebreaker stands.
    return new AnchoredFragmentView(anchor, copy, original.tipView());
  }

  private static String pointKey(FragmentPoint point) {
    StringBuilder sb = new StringBuilder(8 + 64);
    sb.append(point.slot()).append(':');
    for (byte b : point.hash()) {
      sb.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
    }
    return sb.toString();
  }

  /**
   * Splice {@code base}'s prefix in front of {@code fragment} when {@code fragment.anchor()} lies
   * on {@code base}: the result is anchored at {@code base.anchor()} and its points are the base
   * blocks up to and including {@code fragment.anchor()} (i.e. {@code
   * base.fullSequence().subList(base.anchor().isPresent() ? 1 : 0, at + 1)}, where {@code at} is
   * the anchor's index in {@code base.fullSequence()}) followed by {@code fragment.points()}. This
   * is the immutable-tip splice that makes sliding-anchor fragments comparable (upstream {@code
   * cross}). Empty when the anchor does not lie on {@code base}, when a genesis-anchored fragment
   * meets a non-genesis base, or when an empty fragment would need a tip view its spliced last
   * point cannot supply. A genesis-anchored fragment splices only onto a genesis base (its fork
   * point is genesis).
   */
  public static Optional<AnchoredFragmentView> splicePrefix(
      AnchoredFragmentView base, AnchoredFragmentView fragment) {
    Objects.requireNonNull(base, "base");
    Objects.requireNonNull(fragment, "fragment");
    if (fragment.anchor().isEmpty()) {
      return base.anchor().isEmpty() ? Optional.of(fragment) : Optional.empty();
    }
    FragmentPoint anchor = fragment.anchor().orElseThrow();
    List<FragmentPoint> baseSeq = base.fullSequence();
    int at = -1;
    for (int i = baseSeq.size() - 1; i >= 0; i--) {
      if (baseSeq.get(i).sameBlockAs(anchor)) {
        at = i;
        break;
      }
    }
    if (at < 0) {
      return Optional.empty();
    }
    int from = base.anchor().isPresent() ? 1 : 0;
    List<FragmentPoint> points = new ArrayList<>();
    if (at + 1 > from) {
      points.addAll(baseSeq.subList(from, at + 1));
    }
    points.addAll(fragment.points());
    if (points.isEmpty()) {
      return Optional.of(AnchoredFragmentView.emptyAt(base.anchor()));
    }
    if (fragment.isEmpty()) {
      // The spliced tip is a base point; only base's own tip view can describe it.
      if (base.tipView().isPresent()
          && !baseSeq.isEmpty()
          && baseSeq.get(baseSeq.size() - 1).sameBlockAs(points.get(points.size() - 1))) {
        return Optional.of(new AnchoredFragmentView(base.anchor(), points, base.tipView()));
      }
      return Optional.empty();
    }
    return Optional.of(new AnchoredFragmentView(base.anchor(), points, fragment.tipView()));
  }

  /**
   * List form of {@link #splicePrefix(AnchoredFragmentView, AnchoredFragmentView)}: {@code
   * prefixOldestFirst} is a base fragment's full sequence (its first element is the base anchor,
   * unless the prefix is empty). The result is anchored at that first element (when present) with
   * points {@code prefix[1 .. at]} followed by the fragment's points, exactly as the base form.
   */
  public static Optional<AnchoredFragmentView> splicePrefix(
      List<FragmentPoint> prefixOldestFirst, AnchoredFragmentView fragment) {
    Objects.requireNonNull(prefixOldestFirst, "prefixOldestFirst");
    Objects.requireNonNull(fragment, "fragment");
    if (fragment.anchor().isEmpty()) {
      return prefixOldestFirst.isEmpty() ? Optional.of(fragment) : Optional.empty();
    }
    if (prefixOldestFirst.isEmpty()) {
      return Optional.empty();
    }
    FragmentPoint anchor = fragment.anchor().orElseThrow();
    int at = -1;
    for (int i = prefixOldestFirst.size() - 1; i >= 0; i--) {
      if (prefixOldestFirst.get(i).sameBlockAs(anchor)) {
        at = i;
        break;
      }
    }
    if (at < 0) {
      return Optional.empty();
    }
    List<FragmentPoint> points = new ArrayList<>();
    if (at >= 1) {
      points.addAll(prefixOldestFirst.subList(1, at + 1));
    }
    points.addAll(fragment.points());
    Optional<FragmentPoint> resultAnchor = Optional.of(prefixOldestFirst.get(0));
    if (points.isEmpty()) {
      return Optional.of(AnchoredFragmentView.emptyAt(resultAnchor));
    }
    if (fragment.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(new AnchoredFragmentView(resultAnchor, points, fragment.tipView()));
  }

  /**
   * The length-based rollback guard (CON-22): adopting a candidate that diverges from ours after
   * {@code commonAnchor} rolls back {@code oursSuffixLength} of our blocks; allowed iff that length
   * is at most {@code k}. Weight plays no part — a boosted fork deeper than {@code k} is refused
   * exactly like an unboosted one.
   */
  public static boolean withinRollbackLength(int oursSuffixLength, int k) {
    if (k < 0) {
      throw new IllegalArgumentException("k must be non-negative: " + k);
    }
    return oursSuffixLength <= k;
  }

  /**
   * Evaluate a candidate fragment against ours: normalize to the common anchor, enforce the
   * length-based {@code k} rollback cap, then apply the weighted order (empty candidate suffix
   * keeps ours; empty ours suffix with a non-empty candidate is a strict extension and switches;
   * otherwise total-weight-then-Praos-tiebreak, upstream {@code WithEmptyFragment} + {@code
   * WeightedSelectView}).
   *
   * @param k the length-based security parameter (e.g. {@code ChainDb.maxRollbackDepth()})
   */
  public FragmentDecision evaluate(
      PerasWeightSnapshot snapshot, AnchoredFragmentView ours, AnchoredFragmentView cand, int k) {
    Objects.requireNonNull(snapshot, "snapshot");
    Optional<NormalizedPair> normalized = normalizeToCommonAnchor(ours, cand);
    if (normalized.isEmpty()) {
      return FragmentDecision.NO_COMMON_ANCHOR;
    }
    NormalizedPair pair = normalized.orElseThrow();
    if (!withinRollbackLength(pair.oursSuffix().points().size(), k)) {
      return FragmentDecision.ROLLBACK_TOO_DEEP;
    }
    Optional<WeightedSelectView> candView = WeightedSelectView.of(snapshot, pair.candidateSuffix());
    if (candView.isEmpty()) {
      return FragmentDecision.KEEP_OURS; // empty candidate never switches (WithEmptyFragment)
    }
    Optional<WeightedSelectView> oursView = WeightedSelectView.of(snapshot, pair.oursSuffix());
    if (oursView.isEmpty()) {
      return FragmentDecision.PREFER_CANDIDATE; // strict extension of ours
    }
    return preferCandidate(oursView.orElseThrow(), candView.orElseThrow())
        ? FragmentDecision.PREFER_CANDIDATE
        : FragmentDecision.KEEP_OURS;
  }

  /**
   * Candidate-vs-candidate ranking comparison (upstream {@code compareAnchoredFragments}):
   * normalize the pair, compare weighted views (this order's flavor should be unrestricted for
   * deterministic ranking, mirroring CON36-1). Disjoint pairs are incomparable — returns {@code
   * false} (keep the incumbent), never an invented order.
   */
  public boolean preferCandidateOver(
      PerasWeightSnapshot snapshot,
      AnchoredFragmentView incumbent,
      AnchoredFragmentView challenger) {
    Objects.requireNonNull(snapshot, "snapshot");
    Optional<NormalizedPair> normalized = normalizeToCommonAnchor(incumbent, challenger);
    if (normalized.isEmpty()) {
      return false;
    }
    NormalizedPair pair = normalized.orElseThrow();
    Optional<WeightedSelectView> challengerView =
        WeightedSelectView.of(snapshot, pair.candidateSuffix());
    if (challengerView.isEmpty()) {
      return false;
    }
    Optional<WeightedSelectView> incumbentView = WeightedSelectView.of(snapshot, pair.oursSuffix());
    if (incumbentView.isEmpty()) {
      return true;
    }
    return preferCandidate(incumbentView.orElseThrow(), challengerView.orElseThrow());
  }

  /**
   * The normalized total weights of {@code ours} vs {@code cand} for diagnostics/gates: {@code
   * {oursTotal, candTotal}} over the diverging suffixes (anchor block numbers cancel), or empty
   * when disjoint. Weights are relative suffix weights ({@code points.size() + suffixBoost}), so an
   * empty genesis suffix (0) is strictly lighter than {@code [block 0]} (1).
   */
  public static Optional<long[]> normalizedTotalWeights(
      PerasWeightSnapshot snapshot, AnchoredFragmentView ours, AnchoredFragmentView cand) {
    Objects.requireNonNull(snapshot, "snapshot");
    Optional<NormalizedPair> normalized = normalizeToCommonAnchor(ours, cand);
    if (normalized.isEmpty()) {
      return Optional.empty();
    }
    NormalizedPair pair = normalized.orElseThrow();
    return Optional.of(
        new long[] {
          suffixTotalWeight(snapshot, pair.oursSuffix()),
          suffixTotalWeight(snapshot, pair.candidateSuffix())
        });
  }

  private static long suffixTotalWeight(PerasWeightSnapshot snapshot, AnchoredFragmentView suffix) {
    // Relative suffix weight: points + boost. On contiguous chains after a common anchor the
    // anchor block number cancels identically on both sides, so this preserves every comparison
    // while distinguishing empty genesis (0) from [block 0] (1) and avoiding anchor overflow.
    long boost =
        WeightedSelectView.of(snapshot, suffix).map(WeightedSelectView::weightBoost).orElse(0L);
    return PerasWeightSnapshot.saturatingAdd(suffix.points().size(), boost);
  }
}
