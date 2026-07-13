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

import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Stage E2: chain selection across many peers — pick the best of {our chain} ∪ {all peers'
 * candidate tips} by folding the Praos {@link ChainOrder} (mirrors how ouroboros-consensus filters
 * and folds candidates against the current chain; see lode/research/consensus/chain-selection.md
 * §6).
 *
 * <p>The strict order finds the best CANDIDATE among peers by the Praos {@link ChainOrder}, then
 * asks whether it beats our chain; the surviving incumbent is the chain to adopt. Because the Praos
 * order is non-transitive in the restricted-VRF window, the fold visits peers in a deterministic
 * (sorted) order so the winner is reproducible — and the strictly-longest candidate, the common
 * case, wins regardless of order.
 *
 * <p><b>#171 producer equal-height self-abandon.</b> On a <em>producing</em> multi-peer node that
 * cannot diffuse its own forge (a NAT'd edge producer with no diffusion relay — the leios/magic-164
 * case, the multi-peer counterpart of {@link
 * com.zw3rk.bean.node.SinglePeerForkReorg#forgeShouldDeferToNetworkBranch this policy on the
 * {@code --target} path}), the strict order is wrong at <em>exactly equal height</em>: when our tip
 * is our own forge and it happens to win the VRF tiebreak, strict Praos keeps it — but a private
 * forge no peer can pull is a guaranteed orphan, and re-forging on it strands the producer on a
 * losing fork forever (the #114 100%-orphan strand). Under the {@code abandonOwnForkAtEqualHeight}
 * policy an equal-height competing branch (a <em>different</em> block, i.e. the network's chain)
 * <em>within the {@link ChainOrder} VRF-comparability window</em> (#175) is preferred over our own
 * tip, so bean rejoins the network chain the instant the network matches our height and the next
 * forge gets a fair shot on the adopted tip. An out-of-window equal-height sibling is
 * <em>incomparable</em> under Praos (keep first-seen), so we keep ours rather than churn onto it —
 * the leios fork-convergence RCA. It is OFF for a pure follower and for a producer <em>with</em> a
 * diffusion relay (preview/preprod, whose forges reach the network via {@code --relay} and must
 * keep the strict VRF tiebreak they legitimately win).
 */
public final class MultiPeerSelection {

  private final ChainOrder order;

  /**
   * #171: at exactly equal height, prefer any competing (different-block) peer candidate over our
   * own tip — abandon our un-diffusable forge rather than apply the strict VRF tiebreak. True only
   * on the no-relay multi-peer producer path; false for a pure follower / a relayed producer.
   */
  private final boolean abandonOwnForkAtEqualHeight;

  public MultiPeerSelection(ChainOrder order) {
    this(order, false);
  }

  /**
   * @param abandonOwnForkAtEqualHeight #171: on the no-relay multi-peer producer path, prefer an
   *     equal-height competing peer candidate over our own forge (see the class doc). Off (strict
   *     Praos) for a pure follower / a relayed producer.
   */
  public MultiPeerSelection(ChainOrder order, boolean abandonOwnForkAtEqualHeight) {
    this.order = order;
    this.abandonOwnForkAtEqualHeight = abandonOwnForkAtEqualHeight;
  }

  /**
   * The Praos {@link ChainOrder} this selection folds. Exposed so a caller re-validates a decided
   * switch against the SAME order at commit time (FOLLOW-5) — never a re-invented comparator.
   */
  public ChainOrder order() {
    return order;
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
   */
  public Optional<String> bestPeer(SelectView ourTip, Map<String, SelectView> candidateTips) {
    if (!abandonOwnForkAtEqualHeight) {
      // The original strict fold — preserved exactly so existing paths are byte-identical. Sorted
      // iteration ⇒ a deterministic winner under the non-transitive restricted-VRF order.
      SelectView incumbent = ourTip;
      String winner = null;
      for (Map.Entry<String, SelectView> e : new TreeMap<>(candidateTips).entrySet()) {
        if (order.preferCandidate(incumbent, e.getValue())) {
          incumbent = e.getValue();
          winner = e.getKey();
        }
      }
      return Optional.ofNullable(winner);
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
    // candidate is never abandoned to (our newest block may yet be adopted), nor a peer serving OUR
    // OWN block back (same view ⇒ not a competing branch — our block is diffusing).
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
    if (bestView.blockNo() == ourTip.blockNo()
        && !sameBlock(ourTip, bestView)
        && order.withinVrfWindow(ourTip, bestView)) {
      return Optional.of(bestCand);
    }
    return Optional.empty();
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
    String best = null;
    SelectView bestView = null;
    for (Map.Entry<String, SelectView> e : new TreeMap<>(candidateTips).entrySet()) {
      if (bestView == null || order.preferCandidate(bestView, e.getValue())) {
        bestView = e.getValue();
        best = e.getKey();
      }
    }
    return Optional.ofNullable(best);
  }

  /**
   * Whether two tips are the same block (a peer serving our own chain back, not a competing fork):
   * equal height, slot, issuer and certified VRF output. A genuine equal-height fork differs in the
   * VRF (a different leader / a self-issued double-forge), so this cleanly excludes only identity.
   */
  private static boolean sameBlock(SelectView a, SelectView b) {
    return a.blockNo() == b.blockNo()
        && a.slot() == b.slot()
        && Arrays.equals(a.issuer(), b.issuer())
        && Arrays.equals(a.tieBreakVRF(), b.tieBreakVRF());
  }
}
