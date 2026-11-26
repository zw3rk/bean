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

/**
 * The Praos chain-selection order — bean's faithful reimplementation of the ouroboros-consensus
 * {@code ChainOrder} over {@code SelectView} / {@code PraosTiebreakerView}. Decides, given our
 * current chain tip and a candidate tip, whether to switch to the candidate. See
 * lode/research/consensus/chain-selection.md (sourced + reconciled in REVIEW.md).
 *
 * <p>The order, in clause order — {@code preferCandidate(ours, cand)}:
 *
 * <ol>
 *   <li><b>Longest chain.</b> A strictly higher tip {@code blockNo} wins. (Praos is longest-chain,
 *       not density.)
 *   <li><b>Tie (equal {@code blockNo}) — the Praos tiebreak:</b>
 *       <ul>
 *         <li><b>Same slot AND same issuer</b> ⇒ prefer the higher {@code issueNo}
 *             (operational-cert counter; the opcert-rotation / self-issue case). On equal {@code
 *             issueNo}, fall to the VRF tiebreak.
 *         <li><b>VRF tiebreak</b>, consulted only when the slot distance is within the flavor's
 *             window ({@link VrfTiebreakerFlavor.Restricted#maxDistSlots}, 5 for Conway): prefer
 *             the <b>numerically smaller</b> raw VRF output. Beyond the window the same-length
 *             chains are equally preferable and we keep ours (first-seen wins; the order is
 *             non-transitive here, by design).
 *       </ul>
 * </ol>
 *
 * <p><b>Not in scope of this comparator:</b> the <em>k-bound</em> (never reorg deeper than {@code
 * k}). That is a selection-level constraint enforced structurally where candidates are built and
 * applied (the anchored candidate fragment / {@code ChainDb.switchToFork}), not a property of a
 * pairwise {@link SelectView} comparison — see the plan's Stage B/C.
 *
 * <p>The comparator is pure and immutable; share one freely across virtual threads.
 */
public final class ChainOrder {

  private final VrfTiebreakerFlavor flavor;

  public ChainOrder(VrfTiebreakerFlavor flavor) {
    this.flavor = flavor;
  }

  /** The deployed Conway-and-later order: {@code RestrictedVRFTiebreaker 5}. */
  public static ChainOrder conway() {
    return new ChainOrder(VrfTiebreakerFlavor.CONWAY);
  }

  /** The pre-Conway order: {@code UnrestrictedVRFTiebreaker} (always consult the VRF tiebreak). */
  private static final ChainOrder UNRESTRICTED =
      new ChainOrder(new VrfTiebreakerFlavor.Unrestricted());

  /**
   * Should we switch from {@code ours} to the candidate {@code cand}? Returns {@code true} only
   * when the candidate is <em>strictly</em> preferred; a tie (or "equally preferable") keeps {@code
   * ours} (non-reflexive — first-seen wins).
   */
  public boolean preferCandidate(SelectView ours, SelectView cand) {
    // Clause 1 — longest chain, compared first; the tiebreak is consulted only at equal length.
    if (cand.blockNo() != ours.blockNo()) {
      return cand.blockNo() > ours.blockNo();
    }

    // Clause 2a — opcert issueNo, armed only when slot AND issuer are identical (which also implies
    // the VRFs coincide, so the counter is the meaningful discriminator: the self-issue case).
    boolean issueNoArmed =
        ours.slot() == cand.slot() && Arrays.equals(ours.issuer(), cand.issuer());
    if (issueNoArmed && cand.issueNo() != ours.issueNo()) {
      return cand.issueNo() > ours.issueNo(); // prefer the higher operational-cert counter
    }

    // Clause 2b — VRF tiebreak, gated by the flavor's slot-distance window. The numerically SMALLER
    // raw VRF output is preferred (upstream compares `Down . ptvTieBreakVRF`). Beyond the window
    // (or on equal/greater VRF) we keep ours.
    if (!vrfArmed(ours, cand)) {
      return false; // incomparable within the restricted window ⇒ keep ours
    }
    // cmp > 0 ⇔ ours' VRF is larger ⇔ the candidate's is smaller ⇔ switch.
    return Arrays.compareUnsigned(ours.tieBreakVRF(), cand.tieBreakVRF()) > 0;
  }

  /**
   * The cross-revision <b>VRF union</b>: true when <em>either</em> upstream Praos revision prefers
   * the candidate — the deployed restricted order ({@link #preferCandidate}) or the pre-Conway
   * unrestricted order (which always consults the VRF tiebreak). The two revisions agree
   * everywhere except out-of-window equal-height pairs (restricted abstains as "incomparable, keep
   * first-seen"; unrestricted compares the VRF), so the union adds exactly one case over the
   * deployed order: an out-of-window candidate with a strictly smaller VRF. Stated as a union
   * (rather than inlining the unrestricted compare) so it stays correct if the deployed flavor
   * ever changes.
   *
   * <p>Note the implication only runs one way: restricted-prefer always implies
   * unrestricted-prefer (the clauses are identical except the VRF arming, which the restricted
   * order satisfies whenever it fires on the VRF).
   *
   * <p><b>What this does NOT claim.</b> The VRF flavor is ERA-selected <em>within one
   * revision</em> (pre-Conway ⇒ unrestricted, Conway on ⇒ restricted): no upstream node on a
   * Conway-era net (magic-164 runs Conway/Dijkstra) makes the out-of-window VRF switch, so "a
   * real upstream node makes this switch too" is false there. The union is the low-density-Leios
   * crossing rejoin's evidence rule ({@code MultiPeerSelection.bestPeer}) anyway, for the #171
   * reason, not the cross-revision one: a provably-private own tip (no peer mirrors it) is a
   * guaranteed orphan, so converging onto the network branch at the crossing strands nothing —
   * while skating past strands the producer on a losing fork. The rejoin is therefore staged
   * OFF/MONITOR/ENFORCE (default OFF), not enabled by the union alone.
   */
  public boolean preferCandidateUnion(SelectView ours, SelectView cand) {
    if (preferCandidate(ours, cand)) {
      return true; // the deployed revision accepts — no need to consult the older one
    }
    return UNRESTRICTED.preferCandidate(ours, cand);
  }

  /**
   * #175 (leios follow fork-convergence): whether two equal-height tips are close enough in slot
   * for the Praos VRF tiebreak to be armed under this flavor — i.e. genuinely comparable siblings
   * rather than "incomparable, keep first-seen" (Conway {@code RestrictedVRFTiebreaker 5}: within 5
   * slots). Exposed so the {@link MultiPeerSelection} equal-height self-abandon reuses the SAME
   * window this comparator folds — never a re-invented distance rule — abandoning our own forge
   * only to a VRF-comparable competing branch and keeping ours (matching {@link #preferCandidate})
   * against an out-of-window sibling the order has no basis to prefer. Slot equality/adjacency, not
   * block height, is checked here — call it only after confirming {@code a.blockNo() ==
   * b.blockNo()}.
   */
  public boolean withinVrfWindow(SelectView a, SelectView b) {
    return vrfArmed(a, b);
  }

  /** Whether the VRF tiebreak is consulted for this pair, per the flavor. */
  private boolean vrfArmed(SelectView a, SelectView b) {
    return switch (flavor) {
      case VrfTiebreakerFlavor.Unrestricted u -> true;
      case VrfTiebreakerFlavor.Restricted r ->
          Long.compareUnsigned(slotDistance(a.slot(), b.slot()), r.maxDistSlots()) <= 0;
    };
  }

  /** Unsigned-safe absolute slot distance (slots are unsigned in the protocol). */
  private static long slotDistance(long s, long t) {
    return Long.compareUnsigned(s, t) >= 0 ? s - t : t - s;
  }
}
