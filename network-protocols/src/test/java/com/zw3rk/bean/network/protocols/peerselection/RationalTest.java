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
package com.zw3rk.bean.network.protocols.peerselection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** Exact-arithmetic tests for {@link Rational} (the ledger-peer stake key type). */
final class RationalTest {

  @Test
  void reducesToLowestTerms() {
    assertEquals(Rational.of(1, 2), Rational.of(2, 4));
    assertEquals(Rational.of(1, 2), Rational.of(50, 100));
    assertEquals(Rational.ONE, Rational.of(7, 7));
  }

  @Test
  void normalizesNegativeDenominator() {
    assertEquals(Rational.of(-1, 2), Rational.of(1, -2));
  }

  @Test
  void arithmeticIsExact() {
    assertEquals(Rational.of(5, 6), Rational.of(1, 2).add(Rational.of(1, 3)));
    assertEquals(Rational.of(1, 3), Rational.of(1, 2).multiply(Rational.of(2, 3)));
    assertEquals(Rational.of(2, 1), Rational.of(1, 2).divide(Rational.of(1, 4)));
  }

  @Test
  void comparesByValue() {
    assertTrue(Rational.of(1, 3).compareTo(Rational.of(1, 2)) < 0);
    assertEquals(0, Rational.of(2, 4).compareTo(Rational.of(1, 2)));
  }

  @Test
  void fromDoubleIsExactForFiniteDecimals() {
    assertEquals(Rational.of(1, 2), Rational.fromDouble(0.5));
    assertEquals(Rational.of(1, 4), Rational.fromDouble(0.25));
    assertEquals(Rational.of(2, 1), Rational.fromDouble(2.0));
  }

  @Test
  void rejectsZeroDenominator() {
    assertThrows(IllegalArgumentException.class, () -> Rational.of(1, 0));
    assertThrows(ArithmeticException.class, () -> Rational.of(1, 2).divide(Rational.ZERO));
  }
}
