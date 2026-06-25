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

/**
 * The resume decision for a <b>snapshot-less / from-genesis</b> node (e.g. the magic-164 Leios
 * testnet): given a reopened durable UTxO overlay and the durable chain-store tip, decide whether
 * the overlay's pre-existing runs can be re-followed over, or must be reset to genesis and rebuilt.
 *
 * <p><b>Why this exists.</b> Without a snapshot there is no base to rebuild over, so a stale
 * overlay cannot be reset to a snapshot point — only to genesis. The snapshot-path reset in {@code
 * FullNodeMain} was guarded on {@code basePoint != null}, so the from-genesis case never reset and
 * the node re-followed from slot 0 <i>on top of</i> durable runs left frozen at their highest-
 * flushed slot by an earlier realign-churned follow (the #74 realign rewinds only the in-memory
 * {@code currentPoint}; the flushed runs stay ahead, holding ~1.96M {@code Present} entries the
 * re-followed chain never recreates). That made {@code query utxo} serve a mostly off-chain UTxO
 * set — root-caused live on magic-164, 2026-06-25 (3,176 of the oracle's 55,218 current UTxOs).
 *
 * <p><b>The rule.</b> The reopened runs are reconcilable only when the overlay's checkpoint point
 * is <i>exactly</i> the chain store's current tip — the clean resume the next follow picks up over
 * the existing runs. A genesis/origin checkpoint (slot 0) has no durable runs to be stale, so it is
 * always reconcilable. Anything else — the chain store empty/wiped while the overlay claims a
 * non-genesis point, or the overlay point ahead of / diverging from the chain-store tip — is the
 * stale/inconsistent case and must reset to genesis. The decision is a pure function of the two
 * points (no I/O, no scan), so it is unit-testable in isolation.
 */
public record GenesisOverlayResume() {

  /**
   * Whether the reopened durable overlay runs must be reset to genesis before re-following.
   *
   * @param overlayPoint the reopened overlay's checkpoint/current point, or empty (no overlay)
   * @param chainStoreTip the durable chain-store tip point, or empty (empty/wiped chain store)
   * @return {@code true} iff the runs cannot be reconciled with the chain store and must be reset
   */
  public static boolean mustResetToGenesis(
      Optional<LedgerPoint> overlayPoint, Optional<LedgerPoint> chainStoreTip) {
    if (overlayPoint.isEmpty()) {
      return false; // no overlay point to be stale (a fresh/empty overlay)
    }
    LedgerPoint overlay = overlayPoint.get();
    if (overlay.slot() == 0) {
      return false; // a genesis/origin checkpoint — no durable runs to be stale
    }
    // Reconcilable only when the reopened runs end exactly at the chain store's current tip (slot +
    // hash). An empty chain store, a tip at a different slot, or a different hash at the same slot
    // all mean the runs cannot be re-followed over cleanly — reset to genesis and rebuild.
    return chainStoreTip
        .filter(tip -> tip.slot() == overlay.slot() && Arrays.equals(tip.hash(), overlay.hash()))
        .isEmpty();
  }
}
