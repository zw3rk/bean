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

import org.junit.jupiter.api.Test;

/**
 * Regression PLT5-10: {@code ExBudget.addSaturating} must saturate a negative overflow at the
 * Plutus {@code CostingInteger = SatInt} floor, not flip the sign to {@code +Long.MAX_VALUE}. The
 * floor is {@code Long.MIN_VALUE} ({@code SatInt} derives {@code Bounded} from {@code Int64}); HC33
 * corrected the expected floor from {@code -Long.MAX_VALUE}, the sign-flip property is unchanged.
 */
class Regression_plt5_10_exbudget_sat {

  /** Two large negative budgets clamp at {@code Long.MIN_VALUE} (adversarial). */
  @Test
  void negativeOverflowSaturatesAtMin() {
    ExBudget result = new ExBudget(-Long.MAX_VALUE, -Long.MAX_VALUE).add(new ExBudget(-10L, -5L));
    assertEquals(
        Long.MIN_VALUE, result.cpu(), "negative cpu overflow must saturate at Long.MIN_VALUE");
    assertEquals(
        Long.MIN_VALUE,
        result.memory(),
        "negative memory overflow must saturate at Long.MIN_VALUE");
  }

  /** The shared saturating helper agrees (adversarial, via the public {@code add} path). */
  @Test
  void satAddHelperSaturatesNegative() {
    assertEquals(Long.MIN_VALUE, CostingFun.satAdd(-Long.MAX_VALUE, -10L));
    assertEquals(Long.MAX_VALUE, CostingFun.satAdd(Long.MAX_VALUE, 10L));
  }

  /** Positive overflow still saturates at {@code +Long.MAX_VALUE} (control). */
  @Test
  void positiveOverflowSaturatesAtMax() {
    ExBudget result = new ExBudget(Long.MAX_VALUE, Long.MAX_VALUE).add(new ExBudget(1L, 1L));
    assertEquals(Long.MAX_VALUE, result.cpu());
    assertEquals(Long.MAX_VALUE, result.memory());
  }

  /** An exact addition is unaffected (control). */
  @Test
  void exactAdditionUnchanged() {
    assertEquals(new ExBudget(8L, 11L), new ExBudget(5L, 7L).add(new ExBudget(3L, 4L)));
    assertEquals(ExBudget.ZERO, ExBudget.ZERO.add(ExBudget.ZERO));
  }
}
