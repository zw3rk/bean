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

import com.zw3rk.bean.consensus.peras.AnchoredFragmentView;
import com.zw3rk.bean.consensus.peras.PerasChainOrder;
import com.zw3rk.bean.consensus.peras.PerasWeightSnapshot;
import com.zw3rk.bean.consensus.peras.WeightedSelectView;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Stage E2: chain selection across many peers — pick the best of {our chain} ∪ {all peers'
 * candidate tips} by folding the Praos {@link ChainOrder} (mirrors how ouroboros-consensus filters
 * and folds candidates against the current chain; see lode/research/consensus/chain-selection.md
 * §6).
 *
 * <p>The strict order first keeps only the candidates the Praos {@link ChainOrder} strictly prefers
 * over our chain (the restricted VRF window gates this step), then ranks the eligible candidates
 * against each other with the unrestricted VRF tiebreak; the winner is the chain to adopt. Because
 * the Praos order is non-transitive in the restricted-VRF window, ranking eligible candidates with
 * the unrestricted order keeps the winner deterministic regardless of peer iteration order — and
 * the strictly-longest candidate, the common case, wins regardless.
 *
 * <p><b>#171 producer equal-height self-abandon.</b> On a <em>producing</em> multi-peer node that
 * cannot diffuse its own forge (a NAT'd edge producer with no diffusion relay — the leios/magic-164
 * case, the multi-peer counterpart of the single-peer fork-reorg policy on the {@code --target}
 * path), the strict order is wrong at <em>exactly equal height</em>: when our tip is our own forge
 * and it happens to win the VRF tiebreak, strict Praos keeps it — but a private forge no peer can
 * pull is a guaranteed orphan, and re-forging on it strands the producer on a losing fork forever
 * (the #114 100%-orphan strand). Under the {@code abandonOwnForkAtEqualHeight} policy an
 * equal-height competing branch (a <em>different</em> block, i.e. the network's chain) <em>within
 * the {@link ChainOrder} VRF-comparability window</em> (#175) is preferred over our own tip, so
 * bean rejoins the network chain the instant the network matches our height and the next forge gets
 * a fair shot on the adopted tip. An out-of-window equal-height sibling with a larger-or-tied VRF
 * is <em>incomparable</em> under Praos (keep first-seen), so we keep ours rather than churn onto it
 * — the leios fork-convergence RCA — but an out-of-window sibling with a strictly smaller VRF is
 * what the pre-Conway revision accepts ({@link ChainOrder#preferCandidateUnion}), so a
 * provably-private tip (no peer mirrors our block) rejoins to it at the crossing instead of skating
 * past into ahead-again — once phase 2c is ENFORCEd via {@link CrossingRejoinMode} (default OFF;
 * the pre-2c abandon path is byte-identical). It is OFF for a pure follower and for a producer
 * <em>with</em> a diffusion relay (preview/preprod, whose forges reach the network via {@code
 * --relay} and must keep the strict VRF tiebreak they legitimately win).
 */
public final class MultiPeerSelection {

  private final ChainOrder order;

  /**
   * #171: at exactly equal height, prefer any competing (different-block) peer candidate over our
   * own tip — abandon our un-diffusable forge rather than apply the strict VRF tiebreak. True only
   * on the no-relay multi-peer producer path; false for a pure follower / a relayed producer.
   */
  private final boolean abandonOwnForkAtEqualHeight;

  /**
   * Peras Wave P2: live weight-snapshot source for {@link #bestPeerWeighted} (EMPTY by default).
   */
  private volatile Supplier<PerasWeightSnapshot> perasSnapshots;

  /** Peras Wave P2: restricted-flavor weighted order over {@link #order} as tiebreaker. */
  private final PerasChainOrder perasOrder;

  /** Peras Wave P2: unrestricted-flavor weighted order for candidate-vs-candidate ranking. */
  private static final PerasChainOrder UNRESTRICTED_PERAS_ORDER =
      new PerasChainOrder(new ChainOrder(new VrfTiebreakerFlavor.Unrestricted()));

  public MultiPeerSelection(ChainOrder order) {
    this(order, false);
  }

  /**
   * @param abandonOwnForkAtEqualHeight #171: on the no-relay multi-peer producer path, prefer an
   *     equal-height competing peer candidate over our own forge (see the class doc). Off (strict
   *     Praos) for a pure follower / a relayed producer.
   */
  public MultiPeerSelection(ChainOrder order, boolean abandonOwnForkAtEqualHeight) {
    this(order, abandonOwnForkAtEqualHeight, () -> PerasWeightSnapshot.EMPTY);
  }

  /**
   * Peras Wave P2: as above, plus the live {@link PerasWeightSnapshot} supplier the weighted
   * fragment path ({@link #bestPeerWeighted}) reads. Defaults to {@link PerasWeightSnapshot#EMPTY}
   * in the other constructors — with an empty snapshot the weighted path delegates to the legacy
   * tip fold byte-for-byte, so {@code --peras} off is zero-behaviour-change.
   */
  public MultiPeerSelection(
      ChainOrder order,
      boolean abandonOwnForkAtEqualHeight,
      Supplier<PerasWeightSnapshot> perasSnapshots) {
    this.order = order;
    this.abandonOwnForkAtEqualHeight = abandonOwnForkAtEqualHeight;
    this.perasSnapshots = Objects.requireNonNull(perasSnapshots, "perasSnapshots");
    this.perasOrder = new PerasChainOrder(order);
  }

  /**
   * Peras Wave P2: rewire the live snapshot source (the follower's cert-arrival wakeup calls this
   * when the cert store is installed). Volatile publication; readers see the latest supplier.
   */
  public void perasSnapshots(Supplier<PerasWeightSnapshot> perasSnapshots) {
    this.perasSnapshots = Objects.requireNonNull(perasSnapshots, "perasSnapshots");
  }

  /** The current Peras weight snapshot (never null; EMPTY when Peras is off). */
  public PerasWeightSnapshot perasWeightSnapshot() {
    PerasWeightSnapshot snapshot = perasSnapshots.get();
    return snapshot == null ? PerasWeightSnapshot.EMPTY : snapshot;
  }

  /** The restricted-flavor weighted order (candidate-vs-ours, mirroring {@link #order}). */
  public PerasChainOrder perasOrder() {
    return perasOrder;
  }

  /**
   * CON36-1: candidate-vs-candidate ranking uses the unrestricted VRF tiebreak, so the winner is
   * deterministic regardless of peer iteration order even when two equal-height candidates are more
   * than {@code vrfTiebreakerMaxSlotDistance} slots apart (upstream {@code
   * compareAnchoredFragments}; the restricted window applies only when comparing a candidate
   * against our own chain).
   */
  private static final ChainOrder UNRESTRICTED_ORDER =
      new ChainOrder(new VrfTiebreakerFlavor.Unrestricted());

  /**
   * The Praos {@link ChainOrder} this selection folds. Exposed so a caller re-validates a decided
   * switch against the SAME order at commit time (FOLLOW-5) — never a re-invented comparator.
   */
  public ChainOrder order() {
    return order;
  }

  /**
   * #171/#175: whether this selection runs the no-relay multi-peer PRODUCER equal-height
   * self-abandon (see the class doc). Exposed so the adopt-side stale-own-fork re-anchor (Fix 1,
   * {@link #staleForkReanchor}) can be gated on the SAME producing path — it must never arm on a
   * pure follower / a relayed producer (preview/preprod), which keep the strict VRF tiebreak they
   * legitimately win.
   */
  public boolean abandonsOwnForkAtEqualHeight() {
    return abandonOwnForkAtEqualHeight;
  }

  /**
   * The peer whose candidate tip is preferred over our chain and every other peer's, or empty when
   * our chain remains preferred. {@code candidateTips} maps a peer id to that peer's candidate tip.
   *
   * <p>Off the abandon policy this is the original single fold — our chain is the incumbent and any
   * candidate the strict {@link ChainOrder} prefers replaces it — <b>byte-for-byte the pre-#171
   * behaviour</b>, so a pure follower / relayed producer (preview/preprod/relays) is unaffected.
   * The abandon policy instead runs two phases so it only ever pits our own tip against the network
   * — never one network candidate against another (which stays strict, so two equal-height network
   * branches don't churn): phase 1 picks the strict-best CANDIDATE among peers, phase 2 decides
   * whether to leave our chain for it.
   *
   * <p>This two-argument form runs the FULL abandon path including phase 2c — i.e. {@link
   * CrossingRejoinMode#ENFORCE} semantics. The live follow path never calls it directly: it calls
   * {@link #bestPeer(SelectView, Map, CrossingRejoinMode, java.util.function.Consumer)} with the
   * configured {@link CrossingRejoinMode} (default OFF), so the crossing rejoin is staged
   * OFF/MONITOR/ENFORCE and the pure fold here stays the ENFORCE reference the MONITOR comparison
   * and the regression suite measure against.
   */
  public Optional<String> bestPeer(SelectView ourTip, Map<String, SelectView> candidateTips) {
    return bestPeer(ourTip, candidateTips, CrossingRejoinMode.ENFORCE, null);
  }

  /**
   * The mode-gated selection: phase 2c (the crossing rejoin) runs only as the mode directs.
   *
   * @param mode OFF skips phase 2c (byte-identical to the pre-2c abandon path); MONITOR evaluates
   *     it and reports the would-be pick to {@code monitor} but still returns the strict/abandon
   *     outcome (never acts); ENFORCE is the full fold ({@link #bestPeer(SelectView, Map)}).
   * @param monitor in MONITOR mode only, receives the would-be rejoin (a null sink means "evaluate
   *     silently"); ignored in OFF/ENFORCE.
   */
  public Optional<String> bestPeer(
      SelectView ourTip,
      Map<String, SelectView> candidateTips,
      CrossingRejoinMode mode,
      java.util.function.Consumer<CrossingRejoinDecision> monitor) {
    if (!abandonOwnForkAtEqualHeight) {
      // CON36-1: keep only the candidates the restricted order strictly prefers over our chain,
      // then rank the eligible ones against each other with the unrestricted order — deterministic
      // regardless of iteration order, and identical to the old fold wherever the old fold was
      // already order-independent (strictly-longer wins, in-window VRF tiebreak).
      return strictBestCandidate(ourTip, candidateTips);
    }
    // #171 producer abandon.
    // Phase 1 — the strict-best candidate among peers (ignores ours), candidate-vs-candidate only.
    Optional<String> best = strictBestCandidate(candidateTips);
    if (best.isEmpty()) {
      return Optional.empty(); // no peers
    }
    String bestCand = best.get();
    SelectView bestView = candidateTips.get(bestCand);
    // Phase 2 — leave our chain for the best candidate? Strict first: a strictly-longer chain (or
    // one
    // that wins the equal-height VRF tiebreak) is always adopted, exactly as strict Praos would.
    if (order.preferCandidate(ourTip, bestView)) {
      return Optional.of(bestCand);
    }
    // Then the abandon: at EXACTLY equal height a DIFFERENT (competing network) branch is preferred
    // over our own un-diffusable forge — keeping ours is a guaranteed orphan. A strictly shorter
    // candidate is never abandoned to (our newest block may yet be adopted). A peer serving OUR OWN
    // block back participates in the fold but can never win it: when the mirror is the race winner
    // our block is diffusing, so keep ours; a strictly better competing branch still outranks the
    // mirror and wins.
    //
    // #175 (leios follow fork-convergence): gate the abandon on the ChainOrder VRF-comparability
    // WINDOW. An equal-height sibling more than the flavor's window away in slot is "incomparable"
    // under Praos (keep first-seen), so abandoning to it is not evidence-based convergence — it is
    // the fork-churn the leios RCA root-caused: bean abandoned its own 134398@3239458 for a peer's
    // 134398@3239500 (42 slots away ≫ the 5-slot window), landing on a worse sibling, then reorged
    // (248 reorgs, re-anchoring to the same ancestor). In-window competitors (the common same-slot
    // fork) STILL abandon, so #171's strand-escape is preserved intact; out-of-window we keep ours
    // (matching {@link ChainOrder#preferCandidate}) and let clause-1 longest-chain converge us by
    // length when the network's branch actually outgrows ours. Reuses the comparator's own window —
    // no re-invented distance rule.
    // The abandon is a race over every same-height candidate the window now admits, ranked by
    // the unrestricted order — not only the globally highest peer: when bestCand is blocked (our
    // own block, out-of-window, or same-height but incomparable) a lesser in-window sibling can
    // still be the evidence-based convergence target.
    String abandonPeer = null;
    SelectView abandonView = null;
    // E41: walk the candidates sorted by key, like phase 1: on a tie in the unrestricted order the
    // first entry is kept, so the pick must not depend on the map's iteration order.
    List<Map.Entry<String, SelectView>> abandonCandidates =
        new ArrayList<>(candidateTips.entrySet());
    abandonCandidates.sort(Map.Entry.comparingByKey());
    for (Map.Entry<String, SelectView> e : abandonCandidates) {
      SelectView v = e.getValue();
      if (v == null || v.blockNo() != ourTip.blockNo() || !order.withinVrfWindow(ourTip, v)) {
        continue;
      }
      if (abandonView == null || UNRESTRICTED_ORDER.preferCandidate(abandonView, v)) {
        abandonPeer = e.getKey();
        abandonView = v;
      }
    }
    if (abandonView != null && !sameBlock(ourTip, abandonView)) {
      return Optional.of(abandonPeer);
    }
    // Phase 2c — the low-density-Leios crossing rejoin (forge-on-partition guard (a)). Staged by
    // {@link CrossingRejoinMode} (default OFF): OFF skips it (byte-identical to the pre-2c abandon
    // path), MONITOR evaluates + reports without acting, ENFORCE rejoins.
    if (mode == null || mode == CrossingRejoinMode.OFF) {
      return Optional.empty();
    }
    Optional<CrossingRejoinDecision> cross = crossingRejoinCandidate(ourTip, candidateTips);
    if (cross.isEmpty()) {
      return Optional.empty();
    }
    if (mode == CrossingRejoinMode.MONITOR) {
      if (monitor != null) {
        monitor.accept(cross.get());
      }
      return Optional.empty(); // soak mode: never act, only report
    }
    return Optional.of(cross.get().peer());
  }

  /**
   * Phase 2c as a pure pick: the crossing-rejoin target, or empty. When the network's competing
   * branch reaches our height OUTSIDE the VRF window (the routine case at 70–180 s block gaps), the
   * window gate above keeps ours and the node skates past the crossing into ahead-again — the
   * 512-block lock-in. Rejoin here iff the cross-revision VRF union ({@link
   * ChainOrder#preferCandidateUnion}) prefers the candidate: a smaller VRF rejoins, a
   * larger-or-tied VRF keeps ours (#175, unchanged). Gated on NO peer holding our own tip block (no
   * mirror): our fork is then provably private — nobody adopted it — rather than diffusing (a
   * mirror means our block may still land, so converge by length instead). Deterministic: the
   * unrestricted minimum over the sorted fold, so the target never depends on peer iteration order;
   * and sticky: once re-joined, our tip IS the adopted block, so a serving peer is a mirror and
   * this phase goes quiet.
   *
   * <p>F4 diffusion grace: the candidate must also be strictly NEWER than our tip (a higher slot).
   * A just-forged block has had no time to diffuse, so surrendering it to a late-diffused
   * out-of-window smaller-VRF sibling before peers mirror it would orphan a block that was still
   * landing. Combined with the out-of-window gate this means the candidate leads our tip by more
   * than the VRF window — our block had its diffusion chance and no peer took it. A same-slot
   * sibling is in-window by construction, so it never reaches this gate (phase 2b owns it).
   *
   * <p>F6 note: this converges ADOPTION. A forge that lands between the candidate's arrival and the
   * selection tick still emits on the old tip — the forge-side VRF gate ({@code ForgeSyncGate},
   * pinned byte-exact by {@code Regression_143}) is untouched, so the adopt-side rejoin and the
   * forge-side gate can disagree out-of-window for one slot. That residual is sized from MONITOR
   * data, not closed here.
   */
  public Optional<CrossingRejoinDecision> crossingRejoinCandidate(
      SelectView ourTip, Map<String, SelectView> candidateTips) {
    if (!abandonOwnForkAtEqualHeight || ourTip == null || candidateTips == null) {
      return Optional.empty();
    }
    // E41: walk the candidates sorted by key: on a tie in the unrestricted order the first entry
    // is kept, so the pick must not depend on the map's iteration order.
    List<Map.Entry<String, SelectView>> sorted = new ArrayList<>(candidateTips.entrySet());
    sorted.sort(Map.Entry.comparingByKey());
    boolean mirror = false;
    String crossPeer = null;
    SelectView crossView = null;
    for (Map.Entry<String, SelectView> e : sorted) {
      SelectView v = e.getValue();
      if (v == null || v.blockNo() != ourTip.blockNo()) {
        continue;
      }
      if (sameBlock(ourTip, v)) {
        mirror = true; // a peer serves our own block back — it is diffusing, not private
        continue;
      }
      if (order.withinVrfWindow(ourTip, v)) {
        continue; // in-window candidates raced (and lost) in the blunt abandon above
      }
      if (v.slot() <= ourTip.slot()) {
        continue; // F4: not yet diffused — a stale sibling must not take a fresher own forge
      }
      if (crossView == null || UNRESTRICTED_ORDER.preferCandidate(crossView, v)) {
        crossPeer = e.getKey();
        crossView = v;
      }
    }
    if (!mirror && crossPeer != null && order.preferCandidateUnion(ourTip, crossView)) {
      return Optional.of(new CrossingRejoinDecision(crossPeer, crossView));
    }
    return Optional.empty();
  }

  /**
   * Phase 2c (the low-density-Leios crossing rejoin) rollout mode, from {@code
   * -Dcardano.bean.follow.crossingRejoin}. Mirrors the stale-fork re-anchor's OFF→MONITOR→ENFORCE
   * staging (cf. {@link StaleForkReanchorMode}):
   *
   * <ul>
   *   <li><b>OFF</b> (default) — never rejoin at the crossing; byte-identical to the pre-2c abandon
   *       path (the node converges by length when the network out-grows it).
   *   <li><b>MONITOR</b> — evaluate the decision identically and LOG what it WOULD rejoin to, but
   *       do NOT act (soak-then-enforce: the owner flips to ENFORCE only after the would-rejoin
   *       lines align with real orphan episodes and never with landings).
   *   <li><b>ENFORCE</b> — rejoin at the crossing (the full fold of {@link #bestPeer(SelectView,
   *       Map)}).
   * </ul>
   */
  public enum CrossingRejoinMode {
    OFF,
    MONITOR,
    ENFORCE;

    /**
     * Parse {@code -Dcardano.bean.follow.crossingRejoin}: {@code off|monitor|enforce}, plus the
     * legacy boolean grammar ({@code true→ENFORCE}, {@code false→OFF}) for symmetry with the other
     * rollout flags. Unset / blank / unknown ⇒ {@link #OFF} (the safe default — an
     * un/mis-configured flag never changes adoption).
     */
    public static CrossingRejoinMode parse(String raw) {
      if (raw == null || raw.isBlank()) {
        return OFF;
      }
      return switch (raw.trim().toLowerCase(Locale.ROOT)) {
        case "off", "false" -> OFF;
        case "monitor" -> MONITOR;
        case "enforce", "true" -> ENFORCE;
        default -> OFF;
      };
    }
  }

  /**
   * Phase 2c: the decided crossing rejoin — the peer whose network branch bean would adopt at the
   * crossing, and the candidate's {@link SelectView} for the greppable monitor/enforce log line.
   */
  public record CrossingRejoinDecision(String peer, SelectView candidate) {}

  // ============================================================ Peras Wave P2: weighted fragments
  //
  // AUDIT (raw-blockNo policies under --peras). Every tip-only policy in this class compares raw
  // blockNo: the strict fold + phase-1 ranking here, the equal-height abandon (phase 2), the
  // crossing rejoin (phase 2c), and staleForkReanchor (Fix 1 below). Under --peras those
  // comparisons are WRONG whenever boosts differ (a shorter-but-heavier fork would be ignored,
  // and an equal-height abandon could drop a heavier boosted tip for a lighter sibling). The
  // weighted path below is therefore the ONLY selection entry point a --peras follower may use:
  // it normalizes fragments to a common anchor, enforces the length-based k cap (CON-22), and
  // ranks by total weight; the legacy producer policies run inside it ONLY over candidates that
  // are not lighter than ours (see bestPeerWeighted). The tip-only methods above stay byte-
  // identical for --peras-off callers and for tests that pin legacy behaviour.

  /**
   * Peras Wave P2 weighted selection over anchored fragments: normalize each candidate against ours
   * at their highest common ancestor, refuse disjoint or deeper-than-{@code k} (length-based,
   * CON-22) candidates, keep those the weighted order prefers, and rank the survivors
   * candidate-vs-candidate with the unrestricted weighted order (deterministic sorted fold,
   * mirroring CON36-1). With an empty snapshot this delegates to the legacy tip fold ({@link
   * #bestPeer(SelectView, Map, CrossingRejoinMode, java.util.function.Consumer)}) exactly. With a
   * non-empty snapshot, when no candidate is weighted-preferred, a pure follower returns empty
   * (never the legacy raw-blockNo fold); on the producer abandon path the equal-weight abandon and
   * crossing rejoin fire only over within-{@code k} normalized pairs of strictly equal total
   * weight.
   *
   * @param ourFragment our anchored fragment (anchor + suffix points + tip view)
   * @param candidateFragments peer id → anchored fragment (each peer's sliding-anchor fragment)
   * @param k the length-based security parameter (rollback cap in blocks)
   * @param mode the crossing-rejoin staging for the weighted phase-2c fallback (see {@link
   *     #bestPeer})
   */
  public Optional<String> bestPeerWeighted(
      AnchoredFragmentView ourFragment,
      Map<String, AnchoredFragmentView> candidateFragments,
      int k,
      CrossingRejoinMode mode,
      java.util.function.Consumer<CrossingRejoinDecision> monitor) {
    Objects.requireNonNull(ourFragment, "ourFragment");
    Objects.requireNonNull(candidateFragments, "candidateFragments");
    PerasWeightSnapshot snapshot = perasWeightSnapshot();
    if (snapshot.isEmpty()) {
      // --peras off (or no certs yet): byte-identical legacy tip fold.
      return bestPeer(tipViewOf(ourFragment), tipViewsOf(candidateFragments), mode, monitor);
    }
    // Weighted eligibility: PREFER_CANDIDATE only (common anchor + within-k +
    // heavier/tiebreak-win).
    List<Map.Entry<String, AnchoredFragmentView>> sorted =
        new ArrayList<>(candidateFragments.entrySet());
    sorted.sort(Map.Entry.comparingByKey());
    String bestPeer = null;
    AnchoredFragmentView bestFragment = null;
    for (Map.Entry<String, AnchoredFragmentView> e : sorted) {
      AnchoredFragmentView cand = e.getValue();
      if (cand == null) {
        continue;
      }
      if (perasOrder.evaluate(snapshot, ourFragment, cand, k)
          != PerasChainOrder.FragmentDecision.PREFER_CANDIDATE) {
        continue;
      }
      if (bestFragment == null
          || UNRESTRICTED_PERAS_ORDER.preferCandidateOver(snapshot, bestFragment, cand)) {
        bestPeer = e.getKey();
        bestFragment = cand;
      }
    }
    if (bestPeer != null) {
      return Optional.of(bestPeer); // weighted winner: producer policies must not override it
    }
    // No weighted winner.
    if (!abandonOwnForkAtEqualHeight) {
      // Pure follower / relayed producer: NEVER fall through to the legacy raw-blockNo fold.
      // That fold would resurrect >k forks and override equal-weight Praos tiebreaks.
      return Optional.empty();
    }
    // Producer equal-weight abandon (phase 2b) + crossing rejoin (phase 2c), implemented
    // directly over normalized pairs: within-k, strictly equal normalized total weight only.
    SelectView ourTip = tipViewOf(ourFragment);
    String abandonPeer = null;
    AnchoredFragmentView abandonFragment = null;
    boolean mirror = false;
    String crossPeer = null;
    AnchoredFragmentView crossFragment = null;
    PerasChainOrder.NormalizedPair crossPair = null;
    for (Map.Entry<String, AnchoredFragmentView> e : sorted) {
      AnchoredFragmentView cand = e.getValue();
      if (cand == null || cand.isEmpty()) {
        continue;
      }
      SelectView candTip = tipViewOf(cand);
      boolean isMirror = sameBlock(ourTip, candTip);
      if (isMirror) {
        mirror = true;
      }
      Optional<PerasChainOrder.NormalizedPair> normalized =
          PerasChainOrder.normalizeToCommonAnchor(ourFragment, cand);
      if (normalized.isEmpty()) {
        continue;
      }
      PerasChainOrder.NormalizedPair pair = normalized.orElseThrow();
      if (!PerasChainOrder.withinRollbackLength(pair.oursSuffix().points().size(), k)) {
        continue; // CON-22: producer policies never resurrect a >k fork
      }
      Optional<long[]> totals = PerasChainOrder.normalizedTotalWeights(snapshot, ourFragment, cand);
      if (totals.isEmpty()) {
        continue;
      }
      long[] pairTotals = totals.orElseThrow();
      if (pairTotals[1] != pairTotals[0]) {
        continue; // strictly equal normalized total weight only (heavier already won phase 1)
      }
      // Phase 2b: equal-weight abandon — in-window race over ALL candidates (mirrors included,
      // BLOCKER-2: excluding mirrors let a worse-VRF sibling win by default and flip-flop with
      // phase 1 every tick); the winner is suppressed below when it IS our own block.
      if (order.withinVrfWindow(ourTip, candTip)) {
        if (abandonFragment == null
            || UNRESTRICTED_PERAS_ORDER.preferCandidateOver(snapshot, abandonFragment, cand)) {
          abandonPeer = e.getKey();
          abandonFragment = cand;
        }
      }
      // Phase 2c candidate collection: out-of-window, strictly fresher slot (F4), different block.
      if (!isMirror && !order.withinVrfWindow(ourTip, candTip) && candTip.slot() > ourTip.slot()) {
        if (crossFragment == null
            || UNRESTRICTED_PERAS_ORDER.preferCandidateOver(snapshot, crossFragment, cand)) {
          crossPeer = e.getKey();
          crossFragment = cand;
          crossPair = pair;
        }
      }
    }
    if (abandonPeer != null
        && abandonFragment != null
        && !sameBlock(ourTip, tipViewOf(abandonFragment))) {
      return Optional.of(abandonPeer);
    }
    // Phase 2c — staged by mode (OFF/unset skips; MONITOR reports without acting; ENFORCE acts).
    if (mode == null || mode == CrossingRejoinMode.OFF) {
      return Optional.empty();
    }
    if (mirror || crossPeer == null || crossFragment == null || crossPair == null) {
      return Optional.empty();
    }
    Optional<WeightedSelectView> oursW = WeightedSelectView.of(snapshot, crossPair.oursSuffix());
    Optional<WeightedSelectView> candW =
        WeightedSelectView.of(snapshot, crossPair.candidateSuffix());
    if (oursW.isEmpty() || candW.isEmpty()) {
      return Optional.empty();
    }
    if (!perasOrder.preferCandidateUnion(oursW.orElseThrow(), candW.orElseThrow())) {
      return Optional.empty();
    }
    if (mode == CrossingRejoinMode.MONITOR) {
      if (monitor != null) {
        monitor.accept(new CrossingRejoinDecision(crossPeer, tipViewOf(crossFragment)));
      }
      return Optional.empty();
    }
    return Optional.of(crossPeer);
  }

  /** {@link #bestPeerWeighted} with crossing-rejoin ENFORCE and no monitor sink. */
  public Optional<String> bestPeerWeighted(
      AnchoredFragmentView ourFragment,
      Map<String, AnchoredFragmentView> candidateFragments,
      int k) {
    return bestPeerWeighted(ourFragment, candidateFragments, k, CrossingRejoinMode.ENFORCE, null);
  }

  /**
   * Peras Wave P2 weighted stale-fork re-anchor: like {@link #staleForkReanchor} but the adoption
   * target is chosen by WEIGHT (a shorter-but-heavier candidate counts — legacy clause (a) by raw
   * blockNo would miss it), and a candidate lighter than our boosted chain never re-anchors us off
   * it. Conditions (b) wall-clock gap, (c) drought, (d) fresher slot are unchanged. Empty snapshot
   * ⇒ delegates to the legacy {@link #staleForkReanchor} on tip views.
   */
  public Optional<StaleForkReanchorDecision> staleForkReanchorWeighted(
      AnchoredFragmentView ourFragment,
      Map<String, AnchoredFragmentView> candidateFragments,
      long wallClockSlot,
      long maxSlotsBehindWallClock,
      long droughtMillis,
      long droughtWindowMillis) {
    return staleForkReanchorWeighted(
        ourFragment,
        candidateFragments,
        wallClockSlot,
        maxSlotsBehindWallClock,
        droughtMillis,
        droughtWindowMillis,
        Integer.MAX_VALUE);
  }

  /**
   * As {@link #staleForkReanchorWeighted(AnchoredFragmentView, Map, long, long, long, long)} plus
   * the length-based rollback cap {@code k} (CON-22): candidates whose normalized rollback of our
   * suffix exceeds {@code k} are rejected outright. When our normalized suffix carries a boost
   * ({@code ourBoost > 0}) the candidate must be at least as heavy; an unboosted stale fork ({@code
   * ourBoost == 0}) keeps the legacy escape to a fresher lighter network chain.
   */
  public Optional<StaleForkReanchorDecision> staleForkReanchorWeighted(
      AnchoredFragmentView ourFragment,
      Map<String, AnchoredFragmentView> candidateFragments,
      long wallClockSlot,
      long maxSlotsBehindWallClock,
      long droughtMillis,
      long droughtWindowMillis,
      int k) {
    Objects.requireNonNull(ourFragment, "ourFragment");
    Objects.requireNonNull(candidateFragments, "candidateFragments");
    PerasWeightSnapshot snapshot = perasWeightSnapshot();
    SelectView ourTip = tipViewOf(ourFragment);
    if (snapshot.isEmpty()) {
      return staleForkReanchor(
          ourTip,
          tipViewsOf(candidateFragments),
          wallClockSlot,
          maxSlotsBehindWallClock,
          droughtMillis,
          droughtWindowMillis);
    }
    if (wallClockSlot < 0) {
      return Optional.empty();
    }
    long wallClockGap = wallClockSlot - ourTip.slot();
    if (wallClockGap < maxSlotsBehindWallClock) {
      return Optional.empty();
    }
    if (droughtMillis < droughtWindowMillis) {
      return Optional.empty();
    }
    List<Map.Entry<String, AnchoredFragmentView>> sorted =
        new ArrayList<>(candidateFragments.entrySet());
    sorted.sort(Map.Entry.comparingByKey());
    String bestPeer = null;
    AnchoredFragmentView bestFragment = null;
    for (Map.Entry<String, AnchoredFragmentView> e : sorted) {
      AnchoredFragmentView cand = e.getValue();
      if (cand == null || cand.isEmpty()) {
        continue;
      }
      if (cand.tipView().orElseThrow().slot() <= ourTip.slot()) {
        continue; // (d) must be fresher by final slot
      }
      // CON-22 (length-based k): a >k rollback candidate is refused outright, however heavy.
      Optional<PerasChainOrder.NormalizedPair> normalized =
          PerasChainOrder.normalizeToCommonAnchor(ourFragment, cand);
      if (normalized.isEmpty()) {
        continue;
      }
      if (!PerasChainOrder.withinRollbackLength(
          normalized.orElseThrow().oursSuffix().points().size(), k)) {
        continue;
      }
      // Never re-anchor OFF a heavier boosted chain onto a lighter one; but an unboosted stale
      // fork keeps the legacy escape to a fresher lighter network chain.
      long ourBoost =
          WeightedSelectView.of(snapshot, normalized.orElseThrow().oursSuffix())
              .map(WeightedSelectView::weightBoost)
              .orElse(0L);
      if (ourBoost > 0) {
        Optional<long[]> totals =
            PerasChainOrder.normalizedTotalWeights(snapshot, ourFragment, cand);
        boolean heavierOrEqual =
            totals.isPresent()
                && Long.compareUnsigned(totals.orElseThrow()[1], totals.orElseThrow()[0]) >= 0;
        if (!heavierOrEqual) {
          continue;
        }
      }
      if (bestFragment == null
          || UNRESTRICTED_PERAS_ORDER.preferCandidateOver(snapshot, bestFragment, cand)) {
        bestPeer = e.getKey();
        bestFragment = cand;
      }
    }
    if (bestPeer == null) {
      return Optional.empty();
    }
    return Optional.of(
        new StaleForkReanchorDecision(
            bestPeer, bestFragment.tipView().orElseThrow(), wallClockGap, droughtMillis));
  }

  /** Tip view of a fragment: its tip view, or an anchor-derived floor view when empty. */
  private static SelectView tipViewOf(AnchoredFragmentView fragment) {
    if (fragment.tipView().isPresent()) {
      return fragment.tipView().orElseThrow();
    }
    long blockNo = fragment.anchorBlockNo();
    long slot = fragment.anchor().map(p -> p.slot()).orElse(-1L);
    return new SelectView(blockNo, slot, new byte[0], -1L, new byte[0]);
  }

  /** Peer → tip-view projection for the legacy folds (empty fragments contribute their floor). */
  private static Map<String, SelectView> tipViewsOf(
      Map<String, AnchoredFragmentView> candidateFragments) {
    Map<String, SelectView> tips = new java.util.LinkedHashMap<>();
    for (Map.Entry<String, AnchoredFragmentView> e : candidateFragments.entrySet()) {
      if (e.getValue() != null) {
        tips.put(e.getKey(), tipViewOf(e.getValue()));
      }
    }
    return tips;
  }

  // ============================================================ Fix 1: stale-own-fork adopt-side
  //                                                              re-anchor (fork-lock escape)

  /**
   * Fix 1 (adopt-side fork-lock escape) rollout mode, from {@code
   * -Dcardano.bean.follow.staleForkReanchor}. Mirrors the forge-side ahead-fork veto's
   * OFF→MONITOR→ENFORCE staging (cf. {@code ForgeSyncGate.PartitionVetoMode} / {@code
   * NodeConfig.ForgeVetoMode}):
   *
   * <ul>
   *   <li><b>OFF</b> (default) — never re-anchor; byte-identical to today (a strictly-higher stale
   *       own-fork is reclaimed only passively, when the network out-grows it by block-number — the
   *       unbounded 17-min freeze the RCA root-caused).
   *   <li><b>MONITOR</b> — evaluate the decision identically and LOG what it WOULD re-anchor to,
   *       but do NOT act (soak-then-enforce: an operator verifies the would-re-anchor lines align
   *       with real fork episodes before enforcing an adopt-path change).
   *   <li><b>ENFORCE</b> — actively re-anchor bean off its stale higher own-fork onto the fresher
   *       network candidate.
   * </ul>
   */
  public enum StaleForkReanchorMode {
    OFF,
    MONITOR,
    ENFORCE;

    /**
     * Parse {@code -Dcardano.bean.follow.staleForkReanchor}: {@code off|monitor|enforce}, plus the
     * legacy boolean grammar ({@code true→ENFORCE}, {@code false→OFF}) for symmetry with the other
     * rollout flags. Unset / blank / unknown ⇒ {@link #OFF} (the safe default — an
     * un/mis-configured flag never changes adoption).
     */
    public static StaleForkReanchorMode parse(String raw) {
      if (raw == null || raw.isBlank()) {
        return OFF;
      }
      return switch (raw.trim().toLowerCase(Locale.ROOT)) {
        case "off", "false" -> OFF;
        case "monitor" -> MONITOR;
        case "enforce", "true" -> ENFORCE;
        default -> OFF;
      };
    }
  }

  /**
   * Fix 1: the decided re-anchor — the peer whose fresher network chain bean should adopt off its
   * stale higher own-fork, the candidate's {@link SelectView}, and the evidence (wall-clock gap in
   * slots, drought age in millis) for the greppable monitor/enforce log line.
   */
  public record StaleForkReanchorDecision(
      String peer, SelectView candidate, long wallClockGap, long droughtMillis) {}

  /**
   * Fix 1 (adopt-side escape from a strictly-higher stale own-fork; RCA
   * lode/research/consensus/2026-07-22-leios-sustained-load-tip-wedge.md §6). The pure decision the
   * follower consults when {@link #bestPeer} has declined every candidate (kept bean's own chain):
   * is bean frozen on a private fork it must ACTIVELY abandon to a fresher network candidate,
   * rather than wait — unbounded — for the sparse network to out-grow it by block-number?
   *
   * <p>This mirrors the forge-side {@code ForgeSyncGate.aheadOnPrivateFork} condition on the ADOPT
   * path (the forge veto only stops bean <em>extending</em> the fork; it never triggers an
   * adopt-side abandon). It fires only when <b>all</b> hold — the conjunction is what makes it
   * strictly narrower than the {@code #171} equal-height abandon and #175-safe (never a stale
   * sibling, never first-seen churn, never near the tip):
   *
   * <ul>
   *   <li><b>(a)</b> bean's tip is a strictly-higher private fork — its block number strictly
   *       exceeds the strict-best fetchable candidate's, so {@link #bestPeer} clause-1 (longest
   *       chain) and clause-2 (equal-height abandon) both already declined. An equal-height sibling
   *       is handled there, not here.
   *   <li><b>(b)</b> bean is provably far behind wall-clock — its tip slot trails {@code
   *       wallClockSlot} by ≥ {@code maxSlotsBehindWallClock}. An unknown clock ({@code < 0}) ⇒
   *       keep.
   *   <li><b>(c)</b> a sustained delivery-drought — no network-delivered block for ≥ {@code
   *       droughtWindowMillis} ({@code droughtMillis} measured from the last peer-fetched adoption,
   *       never a self-forge).
   *   <li><b>(d)</b> the strict-best candidate has a FRESHER final slot than bean's tip — real
   *       recent network activity to re-anchor onto, not another stale sibling.
   * </ul>
   *
   * <p>Any unmet / uncertain condition ⇒ {@link Optional#empty()} (KEEP — the safe current
   * behaviour). The candidate's common ancestor is stored (the fork is far inside {@code k}), so
   * the follower re-anchors with a normal reorg — exactly the passive {@code depth=394} recovery
   * the RCA observed, triggered actively instead of waited on. Pure over its inputs, so the exact
   * predicate is unit-testable with no live net.
   *
   * @param ourTip bean's adopted tip view
   * @param candidateTips the per-peer candidate tips (peer id → tip view)
   * @param wallClockSlot the current wall-clock slot, or {@code < 0} if unknown (⇒ never re-anchor)
   * @param maxSlotsBehindWallClock the (b) threshold — how far behind wall-clock proves a stale
   *     fork
   * @param droughtMillis the network-delivery drought age (now − last peer-fetched adoption)
   * @param droughtWindowMillis the (c) threshold — the sustained-drought window
   */
  public Optional<StaleForkReanchorDecision> staleForkReanchor(
      SelectView ourTip,
      Map<String, SelectView> candidateTips,
      long wallClockSlot,
      long maxSlotsBehindWallClock,
      long droughtMillis,
      long droughtWindowMillis) {
    // The strict-best fetchable candidate among peers (the same fold ForgeSyncGate's ahead-fork
    // veto compares bean's tip against). No candidate ⇒ nothing to re-anchor onto ⇒ KEEP.
    Optional<String> best = strictBestCandidate(candidateTips);
    if (best.isEmpty()) {
      return Optional.empty();
    }
    SelectView cand = candidateTips.get(best.get());
    // (a) bean's tip must be a STRICTLY-higher private fork than the network's best chain. A
    // ≤-height candidate is either the longest chain (bestPeer clause-1 already adopts it) or an
    // equal-height sibling (#171/#175 in bestPeer own it) — neither is this escape's job.
    if (ourTip.blockNo() <= cand.blockNo()) {
      return Optional.empty();
    }
    // (b) bean must be PROVABLY far behind wall-clock — never abandon a near-tip higher fork
    // (#175).
    // An unknown clock (< 0) is not evidence ⇒ KEEP.
    if (wallClockSlot < 0) {
      return Optional.empty();
    }
    long wallClockGap = wallClockSlot - ourTip.slot();
    if (wallClockGap < maxSlotsBehindWallClock) {
      return Optional.empty();
    }
    // (c) a SUSTAINED delivery-drought — the network-delivery clock (never a self-forge) has aged
    // past the window, proving bean is deepening a private fork the network is not adopting.
    if (droughtMillis < droughtWindowMillis) {
      return Optional.empty();
    }
    // (d) the candidate must be FRESHER by final slot than bean's stale tip — real recent network
    // activity to re-anchor onto, not another stale sibling.
    if (cand.slot() <= ourTip.slot()) {
      return Optional.empty();
    }
    return Optional.of(
        new StaleForkReanchorDecision(best.get(), cand, wallClockGap, droughtMillis));
  }

  /**
   * P1.1 (#143): the strict-best CANDIDATE among peers by the Praos {@link ChainOrder} — a
   * candidate-vs-candidate fold that ignores our own chain AND the abandon policy — or empty when
   * there are no candidates. This is the "network's best validated chain, tie-broken exactly as
   * fork choice would" that the producer's VRF-aware forge gate ({@code ForgeSyncGate}) compares
   * bean's own tip against. Deterministic under the non-transitive restricted-VRF order via the
   * sorted fold, so the winner is reproducible; the strictly-longest candidate (the common case)
   * wins regardless of order. Shared with {@link #bestPeer}'s abandon phase-1 (one source of
   * truth).
   */
  public Optional<String> strictBestCandidate(Map<String, SelectView> candidateTips) {
    if (candidateTips.isEmpty()) {
      return Optional.empty();
    }
    if (candidateTips.size() == 1) {
      // No ordering to establish: the single candidate wins regardless of order.
      return Optional.ofNullable(candidateTips.keySet().iterator().next());
    }
    String best = null;
    SelectView bestView = null;
    List<Map.Entry<String, SelectView>> ordered = new ArrayList<>(candidateTips.entrySet());
    ordered.sort(Map.Entry.comparingByKey());
    for (Map.Entry<String, SelectView> e : ordered) {
      // CON36-1: candidate-vs-candidate ranking is unrestricted (deterministic under any iteration
      // order); the restricted window gates only comparisons against our own chain.
      if (bestView == null || UNRESTRICTED_ORDER.preferCandidate(bestView, e.getValue())) {
        bestView = e.getValue();
        best = e.getKey();
      }
    }
    return Optional.ofNullable(best);
  }

  /**
   * CON36-1: the strict-best candidate among the peers that strictly beat {@code ourTip} — the
   * eligible set is filtered with the restricted {@link #order} (upstream {@code
   * preferAnchoredCandidate}), and the eligible candidates are ranked against each other with the
   * unrestricted order (upstream {@code compareAnchoredFragments}). Empty when no candidate beats
   * our chain.
   */
  public Optional<String> strictBestCandidate(
      SelectView ourTip, Map<String, SelectView> candidateTips) {
    if (candidateTips.isEmpty()) {
      return Optional.empty();
    }
    if (candidateTips.size() == 1) {
      // No ordering to establish: the single candidate wins iff it beats our tip.
      Map.Entry<String, SelectView> only = candidateTips.entrySet().iterator().next();
      if (!order.preferCandidate(ourTip, only.getValue())) {
        return Optional.empty();
      }
      return Optional.ofNullable(only.getKey());
    }
    String best = null;
    SelectView bestView = null;
    List<Map.Entry<String, SelectView>> ordered = new ArrayList<>(candidateTips.entrySet());
    ordered.sort(Map.Entry.comparingByKey());
    for (Map.Entry<String, SelectView> e : ordered) {
      if (!order.preferCandidate(ourTip, e.getValue())) {
        continue; // not eligible: our chain stays preferred over this candidate
      }
      if (bestView == null || UNRESTRICTED_ORDER.preferCandidate(bestView, e.getValue())) {
        bestView = e.getValue();
        best = e.getKey();
      }
    }
    return Optional.ofNullable(best);
  }

  /**
   * Whether two tips are the same block (a peer serving our own chain back, not a competing fork):
   * equal height, slot, issuer and certified VRF output. A genuine equal-height fork from a
   * different leader differs in issuer (and VRF). A self-issued double-forge (same issuer, same
   * slot) does NOT differ in the VRF output, which is a function of the issuer key and slot only,
   * so it is treated as the same block here (ZD114: intended, not a bug).
   */
  private static boolean sameBlock(SelectView a, SelectView b) {
    return a.blockNo() == b.blockNo()
        && a.slot() == b.slot()
        && Arrays.equals(a.issuer(), b.issuer())
        && Arrays.equals(a.tieBreakVRF(), b.tieBreakVRF());
  }
}
