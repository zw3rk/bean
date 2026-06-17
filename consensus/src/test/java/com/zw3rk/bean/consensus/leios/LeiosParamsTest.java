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
package com.zw3rk.bean.consensus.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Tests for {@link LeiosParams}: the timing arithmetic, the mempool floor, and input validation.
 */
final class LeiosParamsTest {

  // lHdr=2, lVote=5, lDiff=4, sizes, σ_c=0.6, τ=0.75.
  private static LeiosParams params() {
    return new LeiosParams(2, 5, 4, 90_112, 10_485_760, 10_485_760, 60, 100, 3, 4);
  }

  @Test
  void timingWindowsFollowTheSpecFormulae() {
    LeiosParams p = params();
    assertEquals(6, p.equivocationWindow()); // 3·lHdr
    assertEquals(15, p.certInclusionWindow()); // 3·lHdr + lVote + lDiff = 6+5+4
    assertEquals(106, p.votingOpensAt(100)); // announce + 6
    assertEquals(115, p.certDeadlineSlot(100)); // announce + 15
  }

  @Test
  void votingOpenAndDeadlineBoundaries() {
    LeiosParams p = params();
    assertFalse(p.votingOpen(100, 105)); // before announce+6
    assertTrue(p.votingOpen(100, 106)); // exactly at the window
    assertTrue(p.withinCertDeadline(100, 115)); // exactly at the deadline
    assertFalse(p.withinCertDeadline(100, 116)); // past it
  }

  @Test
  void mempoolFloorIsTwiceRbPlusEbTx() {
    LeiosParams p = params();
    assertEquals(2L * (90_112 + 10_485_760), p.minMempoolBytes());
  }

  @Test
  void rejectsNonPositivePeriodsAndBadFractions() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosParams(0, 5, 4, 1, 1, 1, 60, 100, 3, 4)); // lHdr=0
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosParams(2, 5, 4, 1, 1, 1, 101, 100, 3, 4)); // σ_c > 1
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosParams(2, 5, 4, 1, 1, 1, 60, 100, 0, 4)); // τ = 0
  }
}
