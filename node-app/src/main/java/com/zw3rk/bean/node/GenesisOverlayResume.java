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
 * overlay's pre-existing runs can be re-followed over, or must be reset to genesis and rebuilt.
 *
 * <p><b>Why this exists.</b> Without a snapshot there is no base to rebuild over, so a genuinely
 * stale overlay (one whose runs sit on a chain the local store does not hold) cannot be reset to a
 * snapshot point — only to genesis. The snapshot-path reset in {@code FullNodeMain} was guarded on
 * {@code basePoint != null}, so the from-genesis case never reset and the node re-followed from
 * slot 0 <i>on top of</i> durable runs left frozen at their highest-flushed slot by an earlier
 * realign-churned follow. That made {@code query utxo} serve a mostly off-chain UTxO set —
 * root-caused live on magic-164, 2026-06-25.
 *
 * <p><b>The rule (broadened — magic-164, 2026-06-26).</b> A reset is a heavy hammer: it discards
 * every durable run and forces a full from-genesis re-follow, which on a live net never completes
 * before the next restart (the bootstrap relay drops the connection every few minutes) — so a node
 * that resets on <i>every</i> restart is perpetually mid-rebuild and serves almost nothing. We
 * therefore reset <b>only on a genuine divergence</b>, never on a benign checkpoint-lag.
 *
 * <ul>
 *   <li>No overlay point / a genesis (slot 0) checkpoint → never reset (nothing durable to be
 *       stale).
 *   <li>The checkpoint point is <b>on the chain store's chain</b> — the store holds a block at the
 *       checkpoint's hash and that block's slot equals the checkpoint's slot — → <b>never
 *       reset</b>, <i>even when the checkpoint merely lags the chain-store tip</i>. This is the
 *       normal non-clean-shutdown case (the overlay checkpoint trails the chain-store tip after an
 *       unflushed crash, e.g. live: checkpoint slot 2330685 vs chain-store tip 2331687). The resume
 *       picks up at the checkpoint and re-applies the small lag-gap {@code (checkpoint,
 *       chain-store-tip]} forward from the LOCAL chain store — a fast catch-up, not a rebuild.
 *   <li>Otherwise (the checkpoint is NOT on the chain store's chain — an empty/wiped store under a
 *       non-genesis checkpoint, an abandoned fork at the checkpoint's slot, or a checkpoint ahead
 *       of the store with no reconcilable block) → <b>reset to genesis</b>.
 * </ul>
 *
 * <p>The overlay-<i>ahead</i> case (the checkpoint persisted past blocks the chain store lost) is
 * handled <i>before</i> this decision by the {@code NodeFollower} realign heal (#74) on the first
 * connection — it rewinds the overlay's applied point onto the chain store's tip, so by the time we
 * decide here, an overlay that was merely ahead has already been reconciled. The reset is thus the
 * rare genuine-divergence path, not the every-restart lag path that derailed the rebuild. The
 * decision is a pure function of the two points plus an {@code onChain} membership test (no I/O
 * inside the function), so it is unit-testable in isolation.
 */
public record GenesisOverlayResume() {

  /**
   * Whether the reopened durable overlay runs must be reset to genesis before re-following, given a
   * predicate that answers whether a point lies on the chain store's chain (the store holds a block
   * at that point's hash, at that point's slot). This is the form {@code FullNodeMain} uses, wiring
   * {@code onChain} to a {@code chainDb.get(hash)} lookup, so a benign checkpoint-lag resumes over
   * the existing runs while only a genuine divergence resets.
   *
   * @param overlayPoint the reopened overlay's checkpoint/current point, or empty (no overlay)
   * @param chainStoreTip the durable chain-store tip point, or empty (empty/wiped chain store)
   * @param onChain {@code true} iff the given point is on the chain store's chain (slot + hash
   *     match a stored block) — the lag-but-consistent discriminator
   * @return {@code true} iff the runs cannot be reconciled with the chain store and must be reset
   */
  public static boolean mustResetToGenesis(
      Optional<LedgerPoint> overlayPoint,
      Optional<LedgerPoint> chainStoreTip,
      Predicate<LedgerPoint> onChain) {
    if (overlayPoint.isEmpty()) {
      return false; // no overlay point to be stale (a fresh/empty overlay)
    }
    LedgerPoint overlay = overlayPoint.get();
    if (overlay.slot() == 0) {
      return false; // a genesis/origin checkpoint — no durable runs to be stale
    }
    // The checkpoint exactly at the tip is trivially on-chain — reconcilable without consulting the
    // predicate (and lets the two-point overload reuse this method with a tip-only membership
    // test).
    if (chainStoreTip
        .filter(tip -> tip.slot() == overlay.slot() && Arrays.equals(tip.hash(), overlay.hash()))
        .isPresent()) {
      return false;
    }
    // The benign-lag case: the checkpoint lags the chain-store tip but is provably ON the chain the
    // store holds (a block at the checkpoint's hash, at the checkpoint's slot). The next follow
    // resumes at the checkpoint and re-applies the lag-gap forward from the local store — no
    // rebuild.
    if (onChain.test(overlay)) {
      return false;
    }
    // A genuine divergence: the checkpoint is not on the chain store's chain — an empty/wiped store
    // under a non-genesis checkpoint, an abandoned fork at the checkpoint's slot (same slot, wrong
    // hash), or a checkpoint ahead of the store with no reconcilable block. Reset to genesis.
    return true;
  }

  /**
   * The pure two-point form, kept for unit tests that exercise the decision without a chain store.
   * Here "on the chain" degrades to "exactly equals the tip" — so a benign lag (checkpoint below
   * the tip) is treated as a reset, which is conservative but only ever reached by callers that
   * lack a membership oracle. Production ({@code FullNodeMain}) always uses the three-argument form
   * with the real {@code chainDb} lookup, so the benign-lag resume is exercised on the live path.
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
