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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.UtxoOverlayHealth.Verdict;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * The cheap no-gap-invariant health predicate (#75): the overlay point vs the durable chain-store
 * tip. (+) the invariant violation (overlay ahead) is flagged loudly; (-) the healthy and absent
 * cases are quiet.
 */
final class UtxoOverlayHealthTest {

  private static OptionalLong at(long slot) {
    return OptionalLong.of(slot);
  }

  // --- (+) the invariant violation: overlay AHEAD of the chain store ---------------------------

  @Test
  void overlayAheadOfChainStoreIsFlaggedAsViolation() {
    // The field case: overlay at 2341791, chain store durable tip at 2296694.
    UtxoOverlayHealth h = UtxoOverlayHealth.check(at(2_341_791L), at(2_296_694L));
    assertEquals(Verdict.AHEAD, h.verdict());
    assertTrue(h.isInvariantViolated(), "overlay ahead violates the no-gap invariant");
    assertEquals(45_097L, h.divergenceSlots(), "reports the exact divergence magnitude");
    assertTrue(h.message().contains("AHEAD"), "message names the violation: " + h.message());
    assertTrue(h.message().startsWith("⚠"), "loud, operator-facing warning");
  }

  @Test
  void overlayOneSlotAheadIsStillAViolation() {
    UtxoOverlayHealth h = UtxoOverlayHealth.check(at(101L), at(100L));
    assertEquals(Verdict.AHEAD, h.verdict());
    assertEquals(1L, h.divergenceSlots());
  }

  // --- (-) the healthy cases: overlay at, or sanely behind, the chain store --------------------

  @Test
  void overlayEqualToChainStoreIsOk() {
    UtxoOverlayHealth h = UtxoOverlayHealth.check(at(500L), at(500L));
    assertEquals(Verdict.OK, h.verdict());
    assertFalse(h.isInvariantViolated());
    assertEquals(0L, h.divergenceSlots());
  }

  @Test
  void overlaySanelyBehindChainStoreIsOk() {
    // Behind by less than the threshold — the normal catch-up resume, not a violation.
    UtxoOverlayHealth h = UtxoOverlayHealth.check(at(1_000L), at(1_100L));
    assertEquals(Verdict.OK, h.verdict());
    assertEquals(100L, h.divergenceSlots());
  }

  @Test
  void overlayFarBehindChainStoreIsFlaggedButNotAViolation() {
    UtxoOverlayHealth h =
        UtxoOverlayHealth.check(
            at(1_000L), at(1_000L + UtxoOverlayHealth.DEFAULT_BEHIND_THRESHOLD_SLOTS + 1));
    assertEquals(Verdict.FAR_BEHIND, h.verdict());
    assertFalse(h.isInvariantViolated(), "behind is not the no-gap invariant violation");
    assertTrue(h.message().startsWith("⚠"));
  }

  @Test
  void behindExactlyAtThresholdIsOk() {
    UtxoOverlayHealth h =
        UtxoOverlayHealth.check(
            at(1_000L), at(1_000L + UtxoOverlayHealth.DEFAULT_BEHIND_THRESHOLD_SLOTS));
    assertEquals(
        Verdict.OK, h.verdict(), "at the threshold is still OK; only beyond it is flagged");
  }

  // --- (-) absent inputs impose no judgement ---------------------------------------------------

  @Test
  void absentOverlayOrChainStoreIsOk() {
    assertEquals(Verdict.OK, UtxoOverlayHealth.check(OptionalLong.empty(), at(500L)).verdict());
    assertEquals(Verdict.OK, UtxoOverlayHealth.check(at(500L), OptionalLong.empty()).verdict());
    assertEquals(
        Verdict.OK,
        UtxoOverlayHealth.check(OptionalLong.empty(), OptionalLong.empty()).verdict(),
        "no overlay and no chain store — nothing to judge");
  }

  @Test
  void customThresholdIsHonoured() {
    // A tight threshold turns a small lag into FAR_BEHIND; a violation is independent of it.
    assertEquals(Verdict.FAR_BEHIND, UtxoOverlayHealth.check(at(100L), at(160L), 50L).verdict());
    assertEquals(Verdict.OK, UtxoOverlayHealth.check(at(100L), at(140L), 50L).verdict());
    assertEquals(
        Verdict.AHEAD,
        UtxoOverlayHealth.check(at(200L), at(100L), 50L).verdict(),
        "ahead is a violation regardless of the behind-threshold");
  }
}
