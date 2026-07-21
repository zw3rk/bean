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

import static com.zw3rk.bean.node.OverlayResumePolicy.Start.FRESH_FOLD_FROM_SNAPSHOT;
import static com.zw3rk.bean.node.OverlayResumePolicy.Start.RESUME_FROM_CHECKPOINT;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import org.junit.jupiter.api.Test;

/**
 * #157 — the UTxO-overlay resume policy. The off-heap overlay (ADR-0022) checkpoints the
 * post-snapshot UTxO so a restart can resume near the tip. But a live <b>ledger state tracker</b>
 * (the producer / leadership / σ path) seeds its delegation + reward state from the snapshot and
 * advances it <b>only by folding</b> — and that state is <b>not</b> persisted. So resuming the UTxO
 * from a checkpoint ahead of the snapshot would leave σ frozen at the snapshot epoch while the UTxO
 * is at the tip: the desync that made bean miss a mid-history stake change and false-reject a
 * canonical block on leadership (the #149 wedge). The policy: resume only when no ledger tracker is
 * active; otherwise fresh-fold both together from the snapshot.
 */
class OverlayResumePolicyTest {

  private static LedgerPoint p(long slot) {
    byte[] h = new byte[32];
    h[0] = (byte) slot;
    h[31] = (byte) (slot >> 8);
    return new LedgerPoint(slot, h);
  }

  @Test
  void resumesWhenNoLedgerTrackerAndOverlayAheadOfSnapshot() {
    assertEquals(
        RESUME_FROM_CHECKPOINT,
        OverlayResumePolicy.decide(false, p(115_600_000), p(115_149_360)),
        "relay path (no σ): resuming the overlay near the tip is safe and fast");
  }

  @Test
  void freshFoldsWhenLedgerTrackerActiveEvenIfOverlayAhead() {
    // The #157 case: the diagnostic resume that wedged — overlay at the tip, tracker active.
    assertEquals(
        FRESH_FOLD_FROM_SNAPSHOT,
        OverlayResumePolicy.decide(true, p(115_600_000), p(115_149_360)),
        "ledger tracker active: resuming the UTxO ahead of the un-persisted σ state desyncs"
            + " (#157)");
  }

  @Test
  void resumesTheOverlayForAProducerWhenAValidatedLedgerCheckpointIsPresent() {
    // #157 WP-C: with a validated LedgerCheckpoint at the overlay's resumed point, σ+gov+η resume
    // in
    // lockstep with the overlay — so a producer (ledger tracker active) may resume rather than
    // fresh-fold. Without it (4th arg false) the same inputs still fresh-fold (the desync guard).
    assertEquals(
        RESUME_FROM_CHECKPOINT,
        OverlayResumePolicy.decide(true, p(115_600_000), p(115_149_360), true),
        "a validated #157 checkpoint lets a producer resume the overlay in lockstep with σ");
    assertEquals(
        FRESH_FOLD_FROM_SNAPSHOT,
        OverlayResumePolicy.decide(true, p(115_600_000), p(115_149_360), false),
        "no validated checkpoint: a producer still fresh-folds (the #157 desync guard)");
    // The checkpoint flag cannot conjure a resume when the overlay is not even ahead of the base.
    assertEquals(
        FRESH_FOLD_FROM_SNAPSHOT,
        OverlayResumePolicy.decide(true, p(115_149_360), p(115_149_360), true),
        "overlay == base: still a fresh fold even with a checkpoint present");
  }

  @Test
  void freshFoldsWhenOverlayNotAheadOfSnapshot() {
    // Overlay at the snapshot (fresh start) — nothing to resume, fold forward from the base.
    assertEquals(
        FRESH_FOLD_FROM_SNAPSHOT,
        OverlayResumePolicy.decide(false, p(115_149_360), p(115_149_360)),
        "overlay == base: fresh fold (not a resume)");
    assertEquals(
        FRESH_FOLD_FROM_SNAPSHOT,
        OverlayResumePolicy.decide(false, p(115_000_000), p(115_149_360)),
        "overlay behind base: fresh fold");
  }

  @Test
  void freshFoldsWhenEitherPointIsAbsent() {
    assertEquals(FRESH_FOLD_FROM_SNAPSHOT, OverlayResumePolicy.decide(false, null, p(1)));
    assertEquals(FRESH_FOLD_FROM_SNAPSHOT, OverlayResumePolicy.decide(false, p(2), null));
    assertEquals(FRESH_FOLD_FROM_SNAPSHOT, OverlayResumePolicy.decide(true, null, null));
  }

  @Test
  void sameSlotDifferentHashIsNotAResume() {
    // Equal slot but a different hash is not "ahead" — treat as fresh fold, never a half-resume.
    LedgerPoint a = new LedgerPoint(115_149_360, new byte[] {1, 2, 3});
    LedgerPoint b = new LedgerPoint(115_149_360, new byte[] {9, 9, 9});
    assertEquals(FRESH_FOLD_FROM_SNAPSHOT, OverlayResumePolicy.decide(false, a, b));
  }
}
