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

/**
 * #157 — decides whether to resume the off-heap UTxO overlay (ADR-0022) from its on-disk checkpoint
 * or to fresh-fold from the snapshot.
 *
 * <p>The overlay checkpoint lets a relay restart resume near the tip rather than re-following from
 * the snapshot. But the live <b>ledger state tracker</b> (the producer / leadership / σ path) seeds
 * its delegation + reward maps from the snapshot and advances them <b>only by folding blocks</b> —
 * and that ledger state is <b>not</b> persisted. So resuming the UTxO from a checkpoint that is
 * <em>ahead</em> of the snapshot leaves the stake distribution frozen at the snapshot epoch while
 * the UTxO is at the tip: every cert/withdrawal between the snapshot and the checkpoint (e.g. a
 * large mid-history de-delegation) is missing from σ, so the per-pool stake threshold is wrong and
 * leadership false-rejects canonical blocks — the multi-peer follow wedge (#149).
 *
 * <p>Therefore: resume the overlay <b>only</b> when no ledger tracker is active (a pure relay, with
 * no σ to desync); otherwise fresh-fold the UTxO and the ledger state together from the snapshot so
 * they stay at the same point. (A future refinement persists the ledger state alongside the overlay
 * to restore the fast resume for producers too — tracked separately.)
 */
public final class OverlayResumePolicy {

  private OverlayResumePolicy() {}

  /** Where the follow should start after (re)opening the overlay. */
  public enum Start {
    /** Resume from the overlay's checkpoint near the tip (relay path; no σ to desync). */
    RESUME_FROM_CHECKPOINT,
    /**
     * Fresh-fold from the snapshot — either the overlay is not ahead of the snapshot, or a ledger
     * tracker is active and resuming would desync σ (#157).
     */
    FRESH_FOLD_FROM_SNAPSHOT
  }

  /**
   * @param ledgerTrackerActive whether a live ledger state tracker (σ / leadership / epoch state)
   *     will be built — i.e. the snapshot carries ledger state and we run the producer/validating
   *     path. Its delegation/reward state is snapshot-seeded and fold-advanced, and not persisted.
   * @param overlayPoint the overlay's resumed checkpoint point, or {@code null} if none.
   * @param basePoint the snapshot's point, or {@code null} without a snapshot.
   * @return whether to resume the overlay or fresh-fold from the snapshot.
   */
  public static Start decide(
      boolean ledgerTrackerActive, LedgerPoint overlayPoint, LedgerPoint basePoint) {
    boolean ahead =
        overlayPoint != null
            && basePoint != null
            && overlayPoint.slot() > basePoint.slot()
            && !overlayPoint.equals(basePoint);
    if (!ahead) {
      return Start.FRESH_FOLD_FROM_SNAPSHOT; // nothing ahead to resume — fold forward from the base
    }
    // Overlay is ahead: resuming it is safe only without a ledger tracker (pure relay). With a
    // tracker, the un-persisted σ state would stay at the snapshot epoch → desync → false-rejects.
    return ledgerTrackerActive ? Start.FRESH_FOLD_FROM_SNAPSHOT : Start.RESUME_FROM_CHECKPOINT;
  }
}
