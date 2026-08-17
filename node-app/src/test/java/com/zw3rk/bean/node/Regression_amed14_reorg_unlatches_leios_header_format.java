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

import com.zw3rk.bean.consensus.LeiosHeaderFormatDetector;
import org.junit.jupiter.api.Test;

/**
 * A-MED-14 (2026-08-17 pre-publication catalogue) — the follow paths' <b>wiring</b> of {@link
 * LeiosHeaderFormatDetector#rollback(int)}.
 *
 * <p>The detector latches {@code shouldForgeV2()} after {@code K} consecutive canonical 12-field
 * adopts. Only {@code observe} was wired, so a run of 12-field headers that bean adopted and then
 * <b>reorged away</b> kept the verdict latched: the producer then forges 12-field (v2) headers that a
 * still-10-field canonical chain rejects — born orphans — until unrelated adopts happen to scroll the
 * window clear. Every rollback/reorg site on the follow paths must therefore un-observe what it
 * dropped, before observing the branch it switched to.
 *
 * <p>This pins the shared translation ({@link NodeFollower#rollbackAdoptedHeaderFormat}) both call
 * sites use: an exact dropped-block count where the depth is observable (the single-peer {@code
 * RollBackward}: tip-before minus tip-after; the multi-peer switch: {@code
 * ChainDbReorgExecutor.ExecReport#rollbackDepth()}), and a full-window reset where it is not (the #170
 * single-peer fork reorg, whose branch buffer is reset inside the switch).
 */
final class Regression_amed14_reorg_unlatches_leios_header_format {

  private static LeiosHeaderFormatDetector latchedOnV2() {
    LeiosHeaderFormatDetector detector = new LeiosHeaderFormatDetector(3);
    for (int i = 0; i < 3; i++) {
      detector.observe(true); // three consecutive canonical 12-field adopts
    }
    assertTrue(detector.shouldForgeV2(), "precondition: the v2 verdict is latched");
    return detector;
  }

  @Test
  void aReorgThatDropsTheLatchingRunUnlatchesTheV2Verdict() {
    // The single-peer RollBackward shape: the three 12-field blocks that latched v2 are rolled off
    // (tip 1_000 → 997), so the producer must go back to the deploy-safe 10-field forge.
    LeiosHeaderFormatDetector detector = latchedOnV2();
    NodeFollower.rollbackAdoptedHeaderFormat(detector, 1_000L - 997L);
    assertFalse(
        detector.shouldForgeV2(),
        "the adopts the reorg dropped must not keep the v2 verdict latched — the producer would"
            + " forge born-orphan 12-field headers");
  }

  @Test
  void aPartialRollbackStillRequiresTheFullWindowToBeReEarned() {
    // Only ONE of the three latching adopts is rolled off: the window is no longer three consecutive
    // canonical 12-field adopts, so the verdict must drop and be re-earned.
    LeiosHeaderFormatDetector detector = latchedOnV2();
    NodeFollower.rollbackAdoptedHeaderFormat(detector, 1);
    assertFalse(detector.shouldForgeV2(), "a single dropped adopt already breaks the window");
    detector.observe(true);
    assertTrue(
        detector.shouldForgeV2(), "…and one genuinely canonical 12-field adopt re-earns it");
  }

  @Test
  void anUnobservableReorgDepthResetsTheWholeWindow() {
    // The #170 single-peer fork reorg: the depth is not observable at the call site, so the whole
    // window resets and v2 must be re-earned from scratch (three fresh canonical adopts).
    LeiosHeaderFormatDetector detector = latchedOnV2();
    NodeFollower.rollbackAdoptedHeaderFormat(detector, NodeFollower.UNKNOWN_REORG_DEPTH);
    assertFalse(detector.shouldForgeV2(), "the reorg reset the window");
    detector.observe(true);
    detector.observe(true);
    assertFalse(detector.shouldForgeV2(), "two adopts are not the full window");
    detector.observe(true);
    assertTrue(detector.shouldForgeV2(), "three fresh canonical 12-field adopts re-earn v2");
  }

  @Test
  void aForwardExtendAndAnUnwiredDetectorAreNoOps() {
    // A plain forward extend reports rollbackDepth 0 — it must NOT disturb a legitimately latched
    // verdict (that would stop a producer ever switching on a 12-field network).
    LeiosHeaderFormatDetector detector = latchedOnV2();
    NodeFollower.rollbackAdoptedHeaderFormat(detector, 0);
    assertTrue(detector.shouldForgeV2(), "a forward extend drops nothing");

    // A pure follower wires no detector; the call must stay exception-free.
    NodeFollower.rollbackAdoptedHeaderFormat(null, 5);
    NodeFollower.rollbackAdoptedHeaderFormat(null, NodeFollower.UNKNOWN_REORG_DEPTH);
  }
}
