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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * A-HIGH-08 (2026-08-17 pre-publication catalogue) — on a <b>restart-resume</b> TURBO folded blocks
 * PAST the settled boundary.
 *
 * <p>{@code TurboResidueCatchUp.runPass} budgeted a pass as {@code snapshotBlockNo +
 * store.storedBlocks()}. {@code storedBlocks()} counts only THIS run, so after a restart (residue
 * already stored by an earlier run, this run's counter 0) the budget anchored at the SNAPSHOT height
 * S — while {@link FromGenesisSync} resumes the header stream at {@link SyncStore#resumePoint()}, the
 * stored tip H. The pass therefore enumerated {@code target − S} points starting from H and ran
 * {@code H − S} blocks past the settled boundary {@code T−k}: reorgable volatile blocks folded through
 * the settled path (batch witness verify, no per-header VRF/KES) and the follower's validators seeded
 * with η derived from volatile headers — precisely what turbo is defined never to touch. The height it
 * reported reached was wrong by the same amount, so the loop also concluded the pass fell short and
 * handed off early.
 *
 * <p>The fix takes the store's DURABLE tip height when it can report one ({@link
 * SyncStore#storedTipBlockNo()}, answered from the live ChainDb tip by {@link ResidueLedgerStore}) and
 * keeps the old formula only as the fresh-boot fallback. No restart-resume test existed at all.
 */
final class Regression_turbo_residue_restart_resume_budget {

  private static final long SNAPSHOT_HEIGHT = 90_000;
  private static final long BOUNDARY = 97_840; // T−k for T = 100_000, k = 2160

  /** A store stub: a durable tip height (or none) plus a this-run counter, as the real ones report. */
  private record Store(OptionalLong tipBlockNo, long storedThisRun) implements SyncStore {
    @Override
    public Optional<Point> resumePoint() {
      return tipBlockNo.isPresent()
          ? Optional.of(Point.at(tipBlockNo.getAsLong() * 20, new byte[] {0x01}))
          : Optional.empty();
    }

    @Override
    public void applyAndStore(List<byte[]> eraTaggedBlocks) {
      throw new UnsupportedOperationException("budget-only stub");
    }

    @Override
    public long storedBlocks() {
      return storedThisRun;
    }

    @Override
    public long chainLinkViolations() {
      return 0;
    }

    @Override
    public long witnessViolations() {
      return 0;
    }

    @Override
    public OptionalLong storedTipBlockNo() {
      return tipBlockNo;
    }
  }

  // ------------------------------------------------------------- the defect (RED before the fix)

  @Test
  void aRestartResumePassIsBudgetedFromTheStoredTipNotTheSnapshotAnchor() {
    // The restart shape: an earlier run stored the residue up to block 96_000; THIS run's counter is
    // 0 because it just started. The header stream resumes at 96_000 (the store's resumePoint), so
    // the budget must be the 1_840 blocks left to the boundary — not 7_840 (which would run 6_000
    // blocks PAST T−k, into the volatile window).
    SyncStore resumed = new Store(OptionalLong.of(96_000), 0);

    assertEquals(
        96_000,
        TurboResidueCatchUp.storeHeight(resumed, SNAPSHOT_HEIGHT),
        "the pass anchors at the DURABLE stored tip, not at the snapshot height");
    long budget =
        TurboResidueCatchUp.passBudget(
            TurboResidueCatchUp.storeHeight(resumed, SNAPSHOT_HEIGHT), BOUNDARY);
    assertEquals(BOUNDARY - 96_000, budget, "the budget covers only the residue left to T−k");
    assertTrue(
        96_000 + budget <= BOUNDARY,
        "the pass can never enumerate past the settled boundary (it did by H−S before the fix)");
  }

  @Test
  void aStoreAlreadyAtOrPastTheBoundaryAsksForNothing() {
    // A restart where the previous run(s) already reached (or, after a re-probe, sit past) T−k: the
    // pass must be a clean no-op rather than a negative/overshooting budget.
    assertEquals(
        0,
        TurboResidueCatchUp.passBudget(
            TurboResidueCatchUp.storeHeight(new Store(OptionalLong.of(BOUNDARY), 0), SNAPSHOT_HEIGHT),
            BOUNDARY),
        "a store at the boundary asks for nothing");
    assertEquals(
        0,
        TurboResidueCatchUp.passBudget(
            TurboResidueCatchUp.storeHeight(
                new Store(OptionalLong.of(BOUNDARY + 500), 0), SNAPSHOT_HEIGHT),
            BOUNDARY),
        "a store past the boundary never asks for a negative span");
  }

  // ------------------------------------------------------------------ the fresh-boot path is kept

  @Test
  void aFreshBootStillAnchorsAtTheSnapshotAndCountsWhatThisRunStored() {
    // Fresh boot: nothing stored past S yet, so the store reports no durable tip and the historical
    // formula (snapshot + this-run count) is exactly right — it must be preserved.
    SyncStore fresh = new Store(OptionalLong.empty(), 0);
    assertEquals(SNAPSHOT_HEIGHT, TurboResidueCatchUp.storeHeight(fresh, SNAPSHOT_HEIGHT));
    assertEquals(
        BOUNDARY - SNAPSHOT_HEIGHT,
        TurboResidueCatchUp.passBudget(
            TurboResidueCatchUp.storeHeight(fresh, SNAPSHOT_HEIGHT), BOUNDARY),
        "a fresh boot budgets the whole settled residue");

    // Mid-run, before any durable tip is visible, the this-run counter still advances the anchor —
    // so a second pass in the SAME run does not re-request what the first already stored.
    SyncStore midRun = new Store(OptionalLong.empty(), 1_000);
    assertEquals(SNAPSHOT_HEIGHT + 1_000, TurboResidueCatchUp.storeHeight(midRun, SNAPSHOT_HEIGHT));
    assertEquals(
        BOUNDARY - SNAPSHOT_HEIGHT - 1_000,
        TurboResidueCatchUp.passBudget(
            TurboResidueCatchUp.storeHeight(midRun, SNAPSHOT_HEIGHT), BOUNDARY));
  }

  @Test
  void aDurableTipTakesPrecedenceOverTheThisRunCounterSoTheyNeverDoubleCount() {
    // Both signals present (a resumed run that has since stored more): the durable tip already
    // INCLUDES this run's blocks, so adding the counter would double-count and overshoot again.
    SyncStore resumedAndProgressing = new Store(OptionalLong.of(97_000), 1_000);
    assertEquals(
        97_000,
        TurboResidueCatchUp.storeHeight(resumedAndProgressing, SNAPSHOT_HEIGHT),
        "the durable tip is authoritative — never tip + this-run count");
    assertEquals(
        BOUNDARY - 97_000,
        TurboResidueCatchUp.passBudget(
            TurboResidueCatchUp.storeHeight(resumedAndProgressing, SNAPSHOT_HEIGHT), BOUNDARY));
  }
}
