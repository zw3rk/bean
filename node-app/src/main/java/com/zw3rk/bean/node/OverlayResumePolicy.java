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
 * <p>Therefore: resume the overlay when no ledger tracker is active (a pure relay, with no σ to
 * desync) <b>or</b> a #157 {@code LedgerCheckpoint} lets σ + governance + η resume in lockstep with
 * the overlay at the same point ({@code validatedLedgerCheckpoint}); otherwise fresh-fold the UTxO
 * and the ledger state together from the snapshot so they stay at the same point. The checkpoint
 * path is the "persist the ledger state alongside the overlay" refinement — implemented in WP-C
 * ({@code LedgerCheckpointResume} validates the four-way consistency before this flag is set true).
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

  /** Back-compat 3-arg form: no #157 ledger checkpoint present (the pre-#157 behaviour). */
  public static Start decide(
      boolean ledgerTrackerActive, LedgerPoint overlayPoint, LedgerPoint basePoint) {
    return decide(ledgerTrackerActive, overlayPoint, basePoint, false);
  }

  /**
   * @param ledgerTrackerActive whether a live ledger state tracker (σ / leadership / epoch state)
   *     will be built — i.e. the snapshot carries ledger state and we run the producer/validating
   *     path. Its delegation/reward state is snapshot-seeded and fold-advanced.
   * @param overlayPoint the overlay's resumed checkpoint point, or {@code null} if none.
   * @param basePoint the snapshot's point, or {@code null} without a snapshot.
   * @param validatedLedgerCheckpoint whether a #157 {@link
   *     com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointResume#validate validated} ledger
   *     checkpoint is present <b>at the overlay's resumed point</b> — i.e. σ + governance + η are
   *     ALL resumable at exactly that point too. When true, resuming the overlay no longer desyncs
   *     σ (it is resumed in lockstep), so a producer may resume the overlay instead of
   *     fresh-folding.
   * @return whether to resume the overlay or fresh-fold from the snapshot.
   */
  public static Start decide(
      boolean ledgerTrackerActive,
      LedgerPoint overlayPoint,
      LedgerPoint basePoint,
      boolean validatedLedgerCheckpoint) {
    boolean ahead =
        overlayPoint != null
            && basePoint != null
            && overlayPoint.slot() > basePoint.slot()
            && !overlayPoint.equals(basePoint);
    if (!ahead) {
      return Start.FRESH_FOLD_FROM_SNAPSHOT; // nothing ahead to resume — fold forward from the base
    }
    // Overlay is ahead. Resuming it is safe when EITHER no ledger tracker runs (a pure relay, no σ
    // to desync) OR a validated #157 checkpoint lets σ+gov+η resume in lockstep with the overlay at
    // the same point. Without one, the un-persisted σ would stay at the snapshot epoch → desync →
    // false-rejects (the #149 wedge) — so a producer must fresh-fold.
    if (!ledgerTrackerActive || validatedLedgerCheckpoint) {
      return Start.RESUME_FROM_CHECKPOINT;
    }
    return Start.FRESH_FOLD_FROM_SNAPSHOT;
  }
}
