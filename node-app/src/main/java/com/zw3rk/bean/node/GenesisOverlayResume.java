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
package com.zw3rk.bean.node;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.Arrays;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * The resume decision for a <b>snapshot-less / from-genesis</b> node (e.g. the magic-164 Leios
 * testnet): given a reopened durable UTxO overlay and the durable chain store, decide whether the
 * overlay's pre-existing runs can be re-followed over as-is, must be <i>realigned</i> down to the
 * chain-store tip first, or must be reset to genesis and rebuilt.
 *
 * <p><b>Why this exists.</b> Without a snapshot there is no base to rebuild over, so a genuinely
 * stale overlay (one whose runs sit on a chain the local store does not hold) cannot be reset to a
 * snapshot point — only to genesis. The snapshot-path reset in {@code FullNodeMain} was guarded on
 * {@code basePoint != null}, so the from-genesis case never reset and the node re-followed from
 * slot 0 <i>on top of</i> durable runs left frozen at their highest-flushed slot by an earlier
 * realign-churned follow. That made {@code query utxo} serve a mostly off-chain UTxO set —
 * root-caused live on magic-164, 2026-06-25.
 *
 * <p><b>The four outcomes (#84 — magic-164, 2026-06-26).</b> A reset is a heavy hammer: it discards
 * every durable run and forces a full from-genesis re-follow, which on a live net never completes
 * before the next restart (the bootstrap relay drops the connection every few minutes) — so a node
 * that resets on <i>every</i> restart is perpetually mid-rebuild and serves almost nothing. We
 * therefore reset <b>only on a genuine divergence</b> (a fork), and otherwise resume — realigning
 * the overlay down to the chain-store tip first when its checkpoint raced ahead of the durable
 * store on a non-clean restart.
 *
 * <ul>
 *   <li>No overlay point / a genesis (slot 0) checkpoint → {@link Action#RESUME} (nothing durable
 *       to be stale).
 *   <li>The checkpoint point is <b>on the chain store's chain</b> — the store holds a block at the
 *       checkpoint's hash and that block's slot equals the checkpoint's slot — → {@link
 *       Action#RESUME}, <i>even when the checkpoint merely lags the chain-store tip</i>. This is
 *       the normal non-clean-shutdown case (the overlay checkpoint trails the chain-store tip after
 *       an unflushed crash, e.g. live: checkpoint slot 2330685 vs chain-store tip 2331687). The
 *       resume picks up at the checkpoint and re-applies the small lag-gap {@code (checkpoint,
 *       chain-store-tip]} forward from the LOCAL chain store — a fast catch-up, not a rebuild.
 *   <li>The checkpoint is <b>ahead</b> of a <b>non-empty</b> chain-store tip ({@code
 *       checkpoint.slot &gt; tip.slot}) <b>and its descent from that tip is proven</b> (AD15: slot
 *       order alone is not proof — a fork diverging below the tip is also ahead) →
 *       {@link Action#REALIGN_TO_TIP}. This is the benign volatile-lost case: a non-clean restart
 *       drops the chain store's volatile (&lt;k) blocks, so its durable tip lags the overlay
 *       checkpoint that #83's periodic persist wrote at the live tip — yet both sit on the
 *       <i>same</i> chain (the overlay's content {@code ≤ tip} was built following that canonical
 *       chain). Realigning the overlay down to the tip (the #74 {@code realignTo} primitive)
 *       discards the ahead part {@code (tip, checkpoint]} — which the follow re-fetches forward —
 *       and preserves the runs {@code ≤ tip}. Resetting to genesis here would force the
 *       never-finishing from-genesis rebuild (live evidence: checkpoint slot 2391390 vs chain-store
 *       tip 2343292 reset on every restart, magic-164, 2026-06-26).
 *   <li>Otherwise — a <b>genuine divergence</b> (a fork): a block at a common slot {@code ≤
 *       min(checkpoint, tip)} has a <b>conflicting hash</b> (the runs are on a chain the store does
 *       not hold — an abandoned fork at the checkpoint's slot, or a checkpoint off the store's
 *       chain), or the checkpoint is ahead of an <b>empty/wiped</b> chain store (no tip to realign
 *       onto) → {@link Action#RESET_TO_GENESIS}. This is the only remaining reset path.
 * </ul>
 *
 * <p>This is the STARTUP reconciliation; it cooperates with the {@code NodeFollower} realign heal
 * (#74, the in-follow rewind on the first connection) and the #80 first-connection guard. The
 * decision is a pure function of the two points plus an {@code onChain} membership test (no I/O
 * inside the function), so it is unit-testable in isolation.
 */
public record GenesisOverlayResume() {

  /** What the snapshot-less startup reconciliation must do with the reopened durable overlay. */
  public enum Action {
    /** The runs reconcile as-is — resume the follow over them (clean, lag, or genesis/empty). */
    RESUME,
    /**
     * The checkpoint raced ahead of the (non-empty) chain-store tip on the same chain — realign the
     * overlay down to the tip (drop the ahead part, re-fetch it forward), then resume. The benign
     * volatile-lost restart, NOT a fork.
     */
    REALIGN_TO_TIP,
    /** A genuine divergence (a fork, or an ahead checkpoint over an empty store) — rebuild. */
    RESET_TO_GENESIS
  }

  /**
   * The resume action for a reopened durable overlay, given a predicate that answers whether a
   * point lies on the chain store's chain (the store holds a block at that point's hash, at that
   * point's slot). This is the form {@code FullNodeMain} uses, wiring {@code onChain} to a {@code
   * chainDb.get(hash)} lookup, so a benign checkpoint-lag resumes over the existing runs, an
   * ahead-on-the-same-chain checkpoint realigns down to the tip, and only a genuine fork resets.
   *
   * @param overlayPoint the reopened overlay's checkpoint/current point, or empty (no overlay)
   * @param chainStoreTip the durable chain-store tip point, or empty (empty/wiped chain store)
   * @param onChain {@code true} iff the given point is on the chain store's chain (slot + hash
   *     match a stored block) — the lag-but-consistent and fork discriminator
   * @return the {@link Action} the startup reconciliation must take
   */
  public static Action decide(
      Optional<LedgerPoint> overlayPoint,
      Optional<LedgerPoint> chainStoreTip,
      Predicate<LedgerPoint> onChain) {
    return decide(overlayPoint, chainStoreTip, onChain, false, false);
  }

  /**
   * As above, but a pending <b>refold</b> ({@link
   * com.zw3rk.bean.node.leios.LeiosRefoldMarker}) forces {@link Action#RESET_TO_GENESIS}.
   *
   * <p>A ledger diverged by a body-only EB fold is <em>indistinguishable</em> from a healthy one by
   * these points alone — the overlay sits exactly on the chain store's chain and every check below
   * says RESUME. Only the marker knows the CONTENT is wrong, so it must override the point-based
   * decision rather than be folded into it. (2026-08-25: EB 9db9c96f625f, cert slot 1581015 — the
   * node resumed happily over a diverged overlay for a full day.)
   *
   * @param refoldRequired a recovered closure has asked for a from-genesis re-fold
   */
  public static Action decide(
      Optional<LedgerPoint> overlayPoint,
      Optional<LedgerPoint> chainStoreTip,
      Predicate<LedgerPoint> onChain,
      boolean refoldRequired) {
    return decide(overlayPoint, chainStoreTip, onChain, refoldRequired, false);
  }

  /**
   * As above, with {@code aheadLineageProven}: whether the caller can PROVE that an overlay
   * checkpoint ahead of the chain-store tip descends from that tip (the store's chain is the
   * overlay's chain up to the tip).
   *
   * <p>AD15: an ahead checkpoint used to be granted {@link Action#REALIGN_TO_TIP} on slot order
   * alone, after probing only the checkpoint point (which the store, having dropped its volatile
   * blocks, cannot answer). A checkpoint on a fork that diverged <em>below</em> the tip is also
   * "ahead" and shows no same-slot conflict, yet realigning keeps its runs {@code ≤ tip}, which
   * were built on that fork: the node then serves an off-chain UTxO. A realign preserves state, so
   * it needs proof; without it the safe path is the reset.
   *
   * @param aheadLineageProven {@code true} only when the overlay's descent from {@code
   *     chainStoreTip} is established independently of slot order
   */
  public static Action decide(
      Optional<LedgerPoint> overlayPoint,
      Optional<LedgerPoint> chainStoreTip,
      Predicate<LedgerPoint> onChain,
      boolean refoldRequired,
      boolean aheadLineageProven) {
    if (refoldRequired) {
      return Action.RESET_TO_GENESIS;
    }
    if (overlayPoint.isEmpty()) {
      return Action.RESUME; // no overlay point to be stale (a fresh/empty overlay)
    }
    LedgerPoint overlay = overlayPoint.get();
    if (overlay.slot() == 0) {
      return Action.RESUME; // a genesis/origin checkpoint — no durable runs to be stale
    }
    // The checkpoint exactly at the tip is trivially on-chain — reconcilable without consulting the
    // predicate.
    if (chainStoreTip
        .filter(tip -> tip.slot() == overlay.slot() && Arrays.equals(tip.hash(), overlay.hash()))
        .isPresent()) {
      return Action.RESUME;
    }
    // The benign-lag case: the checkpoint lags the chain-store tip but is provably ON the chain the
    // store holds (a block at the checkpoint's hash, at the checkpoint's slot). The next follow
    // resumes at the checkpoint and re-applies the lag-gap forward from the local store — no
    // rebuild.
    if (onChain.test(overlay)) {
      return Action.RESUME;
    }
    // From here the checkpoint is NOT on the chain store's chain. Two shapes:
    //   (a) the checkpoint is AHEAD of a NON-EMPTY chain-store tip — the benign volatile-lost
    //       restart: the store dropped its <k blocks so its durable tip trails the overlay
    //       checkpoint #83 wrote at the live tip, but both sit on the SAME chain (the overlay's
    //       content ≤ tip was built following the canonical chain we durably hold). Realign the
    //       overlay DOWN to the tip — discard the ahead part (re-fetched forward) and keep the runs
    //       ≤ tip — rather than wiping everything to genesis. A genuine fork is excluded here
    //       because it manifests as a CONFLICTING hash at a common slot (≤ tip) — which makes the
    //       store NOT hold the overlay's chain at the tip; in the single-peer follow that built
    //       this overlay, an ahead checkpoint over a non-empty store we durably persisted is on the
    //       same chain, so the realign is safe (the #74 rewind primitive). A same-slot/different-
    //       hash conflict is NOT "ahead" (equal slots) and falls through to the reset below.
    //       AD15: that argument does not hold for a fork that diverged BELOW the tip (no same-slot
    //       conflict shows), so the realign needs the caller's proof of descent.
    // AD15: only with PROOF that the ahead checkpoint descends from the tip. Slot order alone also
    // describes a fork that diverged below the tip, whose runs <= tip would be preserved.
    if (aheadLineageProven && chainStoreTip.filter(tip -> overlay.slot() > tip.slot()).isPresent()) {
      return Action.REALIGN_TO_TIP;
    }
    // (b) A genuine divergence: a fork at a common slot (same slot, conflicting hash — the store
    //     holds a DIFFERENT block there), a checkpoint that lags the tip but is off the store's
    //     chain, or a non-genesis checkpoint over an empty/wiped store (no tip to realign onto).
    //     There is no on-chain anchor to reconcile to — reset to genesis and rebuild.
    return Action.RESET_TO_GENESIS;
  }

  /**
   * Whether the reopened durable overlay runs must be reset to genesis — the boolean projection of
   * {@link #decide}, kept for callers/tests that only distinguish reset from not-reset. A {@link
   * Action#REALIGN_TO_TIP} is NOT a reset (the runs are preserved), so it maps to {@code false}.
   *
   * @param overlayPoint the reopened overlay's checkpoint/current point, or empty (no overlay)
   * @param chainStoreTip the durable chain-store tip point, or empty (empty/wiped chain store)
   * @param onChain {@code true} iff the given point is on the chain store's chain (slot + hash
   *     match a stored block)
   * @return {@code true} iff the action is {@link Action#RESET_TO_GENESIS}
   */
  public static boolean mustResetToGenesis(
      Optional<LedgerPoint> overlayPoint,
      Optional<LedgerPoint> chainStoreTip,
      Predicate<LedgerPoint> onChain) {
    return decide(overlayPoint, chainStoreTip, onChain) == Action.RESET_TO_GENESIS;
  }

  /**
   * The pure two-point form, kept for unit tests that exercise the decision without a chain store.
   * Here "on the chain" degrades to "exactly equals the tip" — so a benign lag (checkpoint below
   * the tip) is treated as a reset, which is conservative but only ever reached by callers that
   * lack a membership oracle. Production ({@code FullNodeMain}) always uses the three-argument form
   * with the real {@code chainDb} lookup.
   *
   * @param overlayPoint the reopened overlay's checkpoint/current point, or empty (no overlay)
   * @param chainStoreTip the durable chain-store tip point, or empty (empty/wiped chain store)
   * @return {@code true} iff the runs cannot be reconciled with the tip alone and must be reset
   */
  public static boolean mustResetToGenesis(
      Optional<LedgerPoint> overlayPoint, Optional<LedgerPoint> chainStoreTip) {
    return mustResetToGenesis(overlayPoint, chainStoreTip, p -> false);
  }
}
