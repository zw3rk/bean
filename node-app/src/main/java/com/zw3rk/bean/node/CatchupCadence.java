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

/**
 * Piece D (lode/plan/leios-adopt-throughput-under-load.md §"no inter-tick idle sleep while actively
 * catching up"): the pure cadence decision {@link MultiPeerFollower#startSelectionTicker} consults
 * every tick to decide whether to skip its idle {@code SELECTION_TICK_MILLIS} sleep and re-run
 * {@code selectAndMaybeSwitch} immediately instead.
 *
 * <p><b>Why a standalone, dependency-free class.</b> {@link MultiPeerFollower} is already large;
 * this rule has zero need for its Mempool/ChainDb/thread plumbing, so extracting it here (a) keeps
 * the new logic out of an already-oversized file, and (b) makes the exact cadence rule unit-
 * testable in complete isolation, with no live chain — the same "drive the real decision directly,
 * skip the live harness" instinct behind Piece A/B's synthetic {@code
 * Regression_leios_adopt_throughput_under_load} (CLAUDE.md "synthesize soaks — don't default to
 * wall-clock").
 *
 * <p><b>The rule.</b> Skip the idle sleep — re-run the tick immediately — only on GENUINE forward
 * progress (our chain tip's block number strictly advanced across the tick: the observable proxy
 * for a {@code ChainSelection.Outcome.SWITCHED} commit — a peer-fetched branch actually landed) AND
 * there remains more backlog to catch up (the tip is still behind the best known validated peer
 * candidate height) AND the consecutive-burst cap has not yet been reached. A benign {@code KEPT}
 * (nothing beat our chain) or a fetch/verify failure ({@code CANNOT_FETCH}) never move the tip, so
 * this can never busy-spin on a failing tick — it always falls through to the normal sleep.
 * Likewise a tip REGRESSION (a deep re-anchor rollback landing at a lower block number) never skips
 * the sleep: only strictly-forward progress counts.
 */
final class CatchupCadence {

  private CatchupCadence() {}

  /**
   * The largest number of back-to-back skipped sleeps before the ticker yields one normal {@code
   * SELECTION_TICK_MILLIS} sleep, so a persistent catch-up cannot monopolise the dedicated
   * chain-select platform thread indefinitely (plan §Piece D "Trade-off/risk").
   */
  static final int BURST_CAP = 8;

  /**
   * Revert flag: {@code -Dcardano.bean.follow.catchupFastPath=false} restores the unconditional
   * pre-Piece-D sleep. Cached at class-load, matching every other {@code -Dcardano.bean.*} runtime
   * flag in this codebase (e.g. {@code MultiPeerFollower#FAIL_OPEN_ENABLED}, {@code
   * MempoolTxProvider#TRACE}) — set once at JVM launch, never mutated at runtime.
   */
  private static final boolean FAST_PATH_ENABLED =
      !"false".equalsIgnoreCase(System.getProperty("cardano.bean.follow.catchupFastPath", "true"));

  /**
   * Production entry point — gated by the {@link #FAST_PATH_ENABLED} flag captured at class-load.
   *
   * @param tipBlockNoBeforeTick our chain tip's block number immediately before the tick
   * @param tipBlockNoAfterTick our chain tip's block number immediately after the tick
   * @param bestCandidateBlockNo the best validated peer candidate height, refreshed every tick
   *     ({@code MultiPeerFollower#bestCandidateBlockNo()}) — {@code Long.MIN_VALUE} if no candidate
   *     is known yet
   * @param consecutiveSkipsSoFar how many sleeps have already been skipped in the current burst
   */
  static boolean shouldSkipSleep(
      long tipBlockNoBeforeTick,
      long tipBlockNoAfterTick,
      long bestCandidateBlockNo,
      int consecutiveSkipsSoFar) {
    return shouldSkipSleep(
        tipBlockNoBeforeTick,
        tipBlockNoAfterTick,
        bestCandidateBlockNo,
        consecutiveSkipsSoFar,
        FAST_PATH_ENABLED);
  }

  /**
   * Test seam: as {@link #shouldSkipSleep(long, long, long, int)}, but with the enabled flag
   * injected explicitly — deterministic (no {@code System.getProperty} / class-load-order
   * dependence) so the revert-flag behaviour is unit-testable without mutating global JVM state.
   */
  static boolean shouldSkipSleep(
      long tipBlockNoBeforeTick,
      long tipBlockNoAfterTick,
      long bestCandidateBlockNo,
      int consecutiveSkipsSoFar,
      boolean fastPathEnabled) {
    if (!fastPathEnabled) {
      return false;
    }
    boolean progressed = tipBlockNoAfterTick > tipBlockNoBeforeTick;
    boolean moreBacklog = tipBlockNoAfterTick < bestCandidateBlockNo;
    return progressed && moreBacklog && consecutiveSkipsSoFar < BURST_CAP;
  }
}
