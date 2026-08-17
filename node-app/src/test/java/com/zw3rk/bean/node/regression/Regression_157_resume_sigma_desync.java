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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.OverlayResumePolicy;
import org.junit.jupiter.api.Test;

/**
 * Regression for the #149 multi-peer follow wedge — root cause #157 (RESUME σ desync), proven live
 * on a live producer (2026-06-24) and cross-checked against Koios.
 *
 * <p><b>The bug.</b> Restarting the producer while keeping {@code db/preview} resumed the off-heap
 * UTxO overlay from its checkpoint near the tip (Preview epoch ~1337/1338), but the ledger state
 * tracker seeds its delegation/reward maps from the snapshot (epoch 1332) and advances them only by
 * folding — and that state is not persisted. Because the follow then resumed from the checkpoint
 * rather than re-folding from the snapshot, the large mid-history active-stake change during epoch
 * 1334 (Preview active_stake 3.10 B → 1.669 B, Koios-confirmed) was never applied to σ. σ stayed at
 * the pre-drop ~3.09 B — about 2× the real total — so a canonical block's pool σ-fraction halved,
 * its leader-threshold halved, and bean false-rejected a followed pool's on-chain block (slot
 * 115524522) on leadership, banning every peer → hard wedge. A fresh fold (delegations + UTxO
 * advancing together) had the correct σ and did not wedge.
 *
 * <p><b>The fix.</b> {@link OverlayResumePolicy#decide} resumes the overlay only when no live
 * ledger tracker is active; with a tracker it fresh-folds both together from the snapshot. This
 * test pins the exact wedge scenario — a ledger tracker active with the overlay resumed ahead of
 * the snapshot — to {@code FRESH_FOLD_FROM_SNAPSHOT}. Against the pre-fix behaviour (always resume
 * when ahead) it fails.
 */
class Regression_157_resume_sigma_desync {

  private static LedgerPoint point(long slot) {
    byte[] hash = new byte[32]; // a distinct, stable 32-byte block hash for the slot
    hash[0] = (byte) slot;
    hash[1] = (byte) (slot >> 8);
    hash[2] = (byte) (slot >> 16);
    return new LedgerPoint(slot, hash);
  }

  /** The snapshot the live producer bootstraps from (Preview epoch 1332). */
  private static final LedgerPoint SNAPSHOT = point(115_149_360);

  /** The overlay checkpoint a prior run left near the tip (epoch ~1337), ahead of the snapshot. */
  private static final LedgerPoint OVERLAY_AT_TIP = point(115_598_696);

  @Test
  void ledgerTrackerActive_resumeAheadOfSnapshot_mustFreshFold() {
    assertEquals(
        OverlayResumePolicy.Start.FRESH_FOLD_FROM_SNAPSHOT,
        OverlayResumePolicy.decide(/* ledgerTrackerActive= */ true, OVERLAY_AT_TIP, SNAPSHOT),
        "a producer resuming an overlay ahead of the snapshot must fresh-fold so σ and the UTxO"
            + " stay at the same point — resuming froze σ at epoch 1332 and wedged (#157/#149)");
  }

  @Test
  void relayWithoutTracker_stillResumesForFastRestart() {
    // The fix must not regress the relay-only fast restart: no σ to desync ⇒ resume is still
    // chosen.
    assertEquals(
        OverlayResumePolicy.Start.RESUME_FROM_CHECKPOINT,
        OverlayResumePolicy.decide(/* ledgerTrackerActive= */ false, OVERLAY_AT_TIP, SNAPSHOT),
        "a pure relay (no leadership/σ) may still resume the overlay near the tip");
  }
}
