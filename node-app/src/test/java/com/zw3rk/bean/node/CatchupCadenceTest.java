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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Piece D (lode/plan/leios-adopt-throughput-under-load.md §"no inter-tick idle sleep while actively
 * catching up", acceptance predicate 5): the pure decision {@link
 * MultiPeerFollower#startSelectionTicker} consults every tick to decide whether to skip its idle
 * {@code SELECTION_TICK_MILLIS} sleep and re-run {@code selectAndMaybeSwitch} immediately.
 *
 * <p>Extracted as a standalone, dependency-free, pure function (no Mempool/ChainDb/thread plumbing)
 * so the exact cadence rule is unit-testable in isolation — mirroring how Piece A/B ({@code
 * Regression_leios_adopt_throughput_under_load}) drive the production sink/mempool directly rather
 * than a live chain. The observable proxy for "the tick SWITCHED" is that our chain tip's block
 * number strictly advanced — a benign {@code KEPT} or a fetch/verify failure {@code CANNOT_FETCH}
 * never move the tip, so this can never busy-spin on a failing tick.
 */
final class CatchupCadenceTest {

  private static final String FAST_PATH_PROPERTY = "cardano.bean.follow.catchupFastPath";

  @AfterEach
  void clearFastPathProperty() {
    // A4 of the de-static plan: the flag is no longer class-load-frozen, so a value one test sets
    // must not leak into the next.
    System.clearProperty(FAST_PATH_PROPERTY);
  }

  @Test
  @DisplayName("skips the sleep on genuine progress with more backlog remaining")
  void skipsSleepOnProgressWithMoreBacklog() {
    // tip advanced 100 -> 116 (a fetched chunk), best candidate is 200 (far more backlog) — the
    // exact shape of a catch-up chunk landing mid-flood.
    assertTrue(CatchupCadence.shouldSkipSleep(100, 116, 200, 0));
  }

  @Test
  @DisplayName("negative: no progress (KEPT/CANNOT_FETCH) never skips the sleep — no busy-spin")
  void neverSkipsSleepOnNoProgress() {
    // The tip did not move even though a peer is far ahead — a benign KEPT or a fetch/verify
    // failure (CANNOT_FETCH). This is the exact shape that must never busy-spin.
    assertFalse(CatchupCadence.shouldSkipSleep(100, 100, 200, 0));
  }

  @Test
  @DisplayName("negative: progress but no more backlog (just reached the tip) sleeps normally")
  void sleepsNormallyOnceAtTheTip() {
    // Advanced right up to the best known candidate height — nothing left to catch up on.
    assertFalse(CatchupCadence.shouldSkipSleep(100, 116, 116, 0));
  }

  @Test
  @DisplayName("negative: a tip regression (deep re-anchor rollback) never skips the sleep")
  void neverSkipsSleepOnRegression() {
    assertFalse(CatchupCadence.shouldSkipSleep(200, 150, 300, 0));
  }

  @Test
  @DisplayName("the consecutive-burst cap yields one normal sleep even under sustained progress")
  void burstCapYieldsANormalSleep() {
    // Genuine progress + backlog remains, but the burst budget for this cycle is exhausted.
    assertTrue(CatchupCadence.shouldSkipSleep(100, 116, 1_000_000, CatchupCadence.BURST_CAP - 1));
    assertFalse(CatchupCadence.shouldSkipSleep(100, 116, 1_000_000, CatchupCadence.BURST_CAP));
  }

  @Test
  @DisplayName("the revert flag, when disabled, restores the unconditional sleep")
  void revertFlagDisablesTheFastPath() {
    // The explicit-flag overload — a deterministic test seam over the production entry point
    // (which reads -Dcardano.bean.follow.catchupFastPath, cached at class-load like every other
    // -Dcardano.bean.* flag in this codebase, e.g. MultiPeerFollower#FAIL_OPEN_ENABLED). Testing
    // the injected-flag overload avoids a System-property-vs-class-load-order race a JUnit test
    // would otherwise have no reliable way to control.
    assertFalse(
        CatchupCadence.shouldSkipSleep(100, 116, 200, 0, false),
        "the flag disabled must restore the unconditional pre-Piece-D sleep");
    assertTrue(
        CatchupCadence.shouldSkipSleep(100, 116, 200, 0, true),
        "the flag enabled (the default) allows the fast path on genuine progress");
  }

  @Test
  @DisplayName(
      "A4 de-static: the PRODUCTION entry point honours the property set AFTER this class loaded")
  void productionEntryPointReadsThePropertyPerCallNotFrozenAtClassLoad() {
    // Before A4 this property was cached into a `static final` at class-load — a value set here,
    // in a test running in a JVM where CatchupCadence has necessarily already classloaded (the
    // tests above just called it), could never take effect; that was exactly the class-load-order
    // hazard CatchupCadence's own javadoc names. This exercises the 4-arg PRODUCTION overload
    // (not the 5-arg injected-flag test seam above) to prove the de-freeze actually works.
    System.setProperty(FAST_PATH_PROPERTY, "false");
    assertFalse(
        CatchupCadence.shouldSkipSleep(100, 116, 200, 0),
        "false, set after class-load, must restore the unconditional sleep — impossible before"
            + " A4");

    System.setProperty(FAST_PATH_PROPERTY, "true");
    assertTrue(
        CatchupCadence.shouldSkipSleep(100, 116, 200, 0),
        "flipping back to true must also take effect without a class reload");
  }
}
