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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** Exact-rational arithmetic used by the reward calculation. */
final class RatioTest {

  @Test
  void reducesAndNormalisesSign() {
    assertEquals(Ratio.of(1, 2), Ratio.of(4, 8));
    assertEquals(Ratio.of(1, 2), Ratio.of(-1, -2));
    assertEquals(Ratio.of(-1, 2), Ratio.of(1, -2));
  }

  @Test
  void arithmeticIsExact() {
    assertEquals(Ratio.of(5, 6), Ratio.of(1, 2).add(Ratio.of(1, 3)));
    assertEquals(Ratio.of(1, 6), Ratio.of(1, 2).subtract(Ratio.of(1, 3)));
    assertEquals(Ratio.of(1, 2), Ratio.of(2, 3).multiply(Ratio.of(3, 4)));
    assertEquals(Ratio.of(2, 1), Ratio.of(1, 2).divide(Ratio.of(1, 4)));
  }

  @Test
  void floorsNonNegativeRatios() {
    assertEquals(3, Ratio.of(7, 2).floorToLong());
    assertEquals(2, Ratio.of(10, 5).floorToLong());
    assertEquals(0, Ratio.of(0, 1).floorToLong());
    assertEquals(252, Ratio.of(6300, 25).floorToLong());
  }

  @Test
  void minAndCompare() {
    assertEquals(Ratio.of(1, 3), Ratio.of(1, 2).min(Ratio.of(1, 3)));
    assertEquals(Ratio.of(1, 3), Ratio.of(1, 3).min(Ratio.of(1, 2)));
    org.junit.jupiter.api.Assertions.assertTrue(Ratio.of(1, 3).compareTo(Ratio.of(1, 2)) < 0);
    org.junit.jupiter.api.Assertions.assertEquals(0, Ratio.of(2, 4).compareTo(Ratio.of(1, 2)));
  }
}
