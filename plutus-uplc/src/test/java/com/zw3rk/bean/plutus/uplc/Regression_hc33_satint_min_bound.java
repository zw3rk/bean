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
package com.zw3rk.bean.plutus.uplc;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression HC33: Plutus {@code SatInt} is a newtype over {@code Int64} deriving {@code Bounded}
 * ({@code plutus-core/satint/src/Data/SatInt.hs}, plutus d42f3e6897:31-32 and 252301cbb7:51-52), so
 * a negative overflow of {@code plusSI}/{@code minusSI}/{@code timesSI} saturates at {@code
 * minBound = -2^63} and an exact in-range result (including {@code -2^63}) is returned unchanged.
 * Bean floored at {@code -(2^63-1)} and lifted an exact {@code -2^63} to it.
 *
 * <p>(-) cases fail before the fix (they returned {@code -Long.MAX_VALUE}); (+) cases hold on both.
 */
final class Regression_hc33_satint_min_bound {

  /** (-) Negative addition overflow saturates at {@code Long.MIN_VALUE}. */
  @Test
  void negativeAddOverflowSaturatesAtInt64MinBound() {
    assertEquals(Long.MIN_VALUE, CostingFun.Sat.add(Long.MIN_VALUE, -1L));
    assertEquals(Long.MIN_VALUE, CostingFun.satAdd(-Long.MAX_VALUE, -10L));
  }

  /** (-) Negative subtraction overflow saturates at {@code Long.MIN_VALUE}. */
  @Test
  void negativeSubOverflowSaturatesAtInt64MinBound() {
    assertEquals(Long.MIN_VALUE, CostingFun.Sat.sub(-2L, Long.MAX_VALUE));
  }

  /** (-) Negative multiplication overflow saturates at {@code Long.MIN_VALUE}. */
  @Test
  void negativeMulOverflowSaturatesAtInt64MinBound() {
    assertEquals(Long.MIN_VALUE, CostingFun.Sat.mul(Long.MAX_VALUE, -2L));
    assertEquals(Long.MIN_VALUE, CostingFun.Sat.mul(-2L, Long.MAX_VALUE));
  }

  /** (-) An exact {@code -2^63} result is not an overflow and is returned unchanged. */
  @Test
  void exactInt64MinBoundIsNotLifted() {
    assertEquals(Long.MIN_VALUE, CostingFun.Sat.sub(-1L, Long.MAX_VALUE));
    assertEquals(Long.MIN_VALUE, CostingFun.Sat.add(-Long.MAX_VALUE, -1L));
    assertEquals(Long.MIN_VALUE, CostingFun.Sat.mul(Long.MIN_VALUE, 1L));
  }

  /** (-) Through a parsed costing function: a negative slope saturates at the Int64 floor. */
  @Test
  void linearCostWithNegativeSlopeSaturatesAtInt64MinBound() {
    CostingFun.Model m =
        CostingFun.parse(
            Map.of(
                "type",
                "linear_in_x",
                "arguments",
                Map.of("intercept", 0L, "slope", -Long.MAX_VALUE)));
    assertEquals(Long.MIN_VALUE, m.fn().cost(new long[] {2L}));
  }

  /** (+) Positive overflow still saturates at {@code Long.MAX_VALUE}. */
  @Test
  void positiveOverflowStillSaturatesAtMax() {
    assertEquals(Long.MAX_VALUE, CostingFun.Sat.add(Long.MAX_VALUE, 1L));
    assertEquals(Long.MAX_VALUE, CostingFun.Sat.sub(0L, Long.MIN_VALUE));
    assertEquals(Long.MAX_VALUE, CostingFun.Sat.mul(-2L, Long.MIN_VALUE));
  }

  /** (+) Exact arithmetic is unchanged. */
  @Test
  void exactArithmeticUnchanged() {
    assertEquals(7L, CostingFun.Sat.add(3L, 4L));
    assertEquals(-1L, CostingFun.Sat.sub(3L, 4L));
    assertEquals(-12L, CostingFun.Sat.mul(3L, -4L));
  }
}
