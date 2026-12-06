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
package com.zw3rk.bean.consensus.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * CN71 — the leadership-settlement window is {@code ceiling (3k / f)} with the exact rational
 * {@code f} (cardano-ledger {@code computeStabilityWindow}), not {@code 3k} times the truncated
 * integer {@code 1/f}.
 */
final class Regression_cn71_stability_window_exact_rational {

  @Test
  void exactRationalFor006IsNotTheTruncatedIntegerPath() {
    // f = 0.06 = 3/50, k = 2160: 3*2160*50/3 = 108_000. The truncated path (1/f -> 16) gives
    // 103_680 (negative: the defect value).
    assertEquals(108_000L, LedgerStateTracker.exactStabilityWindow(2_160, 3, 50));
    assertEquals(103_680L, LedgerStateTracker.stabilityWindowSlots(432_000, 2_160, 16));
  }

  @Test
  void mainnetParametersAreUnchanged() {
    // f = 1/20, k = 2160 (mainnet) and k = 432 (preview): identical to the truncated path.
    assertEquals(129_600L, LedgerStateTracker.exactStabilityWindow(2_160, 1, 20));
    assertEquals(25_920L, LedgerStateTracker.exactStabilityWindow(432, 1, 20));
    assertEquals(
        LedgerStateTracker.stabilityWindowSlots(432_000, 2_160, 20),
        LedgerStateTracker.exactStabilityWindow(2_160, 1, 20));
  }

  @Test
  void ceilingRoundsUp() {
    // 3*10*3/2 = 45 exactly; 3*7*3/2 = 31.5 -> 32.
    assertEquals(45L, LedgerStateTracker.exactStabilityWindow(10, 2, 3));
    assertEquals(32L, LedgerStateTracker.exactStabilityWindow(7, 2, 3));
  }

  @Test
  void unknownParametersGiveNoWindow() {
    assertEquals(-1L, LedgerStateTracker.exactStabilityWindow(0, 1, 20));
    assertEquals(-1L, LedgerStateTracker.exactStabilityWindow(2_160, 0, 20));
  }

  @Test
  void frontierUsesTheWiredWindow() {
    long first = 1_000_000L;
    assertEquals(5L, LedgerStateTracker.settledEpochWithWindow(5, first + 107_999, first, 108_000));
    assertEquals(6L, LedgerStateTracker.settledEpochWithWindow(5, first + 108_000, first, 108_000));
    // the truncated 103_680 window would already have advanced here
    assertEquals(5L, LedgerStateTracker.settledEpochWithWindow(5, first + 105_000, first, 108_000));
    assertEquals(
        Long.MIN_VALUE, LedgerStateTracker.settledEpochWithWindow(-1, first, first, 108_000));
    assertEquals(5L, LedgerStateTracker.settledEpochWithWindow(5, first - 1, first, 108_000));
  }
}
