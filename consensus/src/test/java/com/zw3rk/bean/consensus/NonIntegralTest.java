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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/**
 * The Digits34 fixed-point ln / exp / taylorExpCmp substrate (a port of cardano-ledger's {@code
 * NonIntegral}) that decides Praos leadership (review M-5). Anchors and round-trips confirm the
 * ported continued fraction and Taylor series are correct in the {@link FixedPoint} substrate.
 */
final class NonIntegralTest {

  // Convergence is bounded by lncf/taylorExp's internal eps = 1e-24; a 1e-20 tolerance is ample.
  private static final FixedPoint TOLERANCE =
      FixedPoint.ofRational(BigInteger.ONE, BigInteger.TEN.pow(20));
  private static final FixedPoint THREE = FixedPoint.ofInteger(3);

  private static void assertClose(FixedPoint expected, FixedPoint actual, String why) {
    assertTrue(
        actual.subtract(expected).abs().compareTo(TOLERANCE) < 0,
        why + " (raw " + actual.raw() + ")");
  }

  @Test
  void lnAndExpAnchorValues() {
    assertEquals(FixedPoint.ZERO, NonIntegral.ln(FixedPoint.ONE), "ln 1 = 0 exactly");
    assertEquals(FixedPoint.ONE, NonIntegral.exp(FixedPoint.ZERO), "exp 0 = 1 exactly");
  }

  @Test
  void lnExpRoundTrip() {
    FixedPoint five = FixedPoint.ofInteger(5);
    assertClose(five, NonIntegral.exp(NonIntegral.ln(five)), "exp(ln 5) = 5");
    FixedPoint onePointSevenFive =
        FixedPoint.ofRational(BigInteger.valueOf(7), BigInteger.valueOf(4));
    assertClose(
        onePointSevenFive,
        NonIntegral.ln(NonIntegral.exp(onePointSevenFive)),
        "ln(exp 1.75) = 1.75");
  }

  @Test
  void taylorExpCmpSeparatesBelowAndAbove() {
    // e^1 ≈ 2.718: a threshold of 2 lies below it, 3 above it.
    assertEquals(
        NonIntegral.CompareResult.BELOW,
        NonIntegral.taylorExpCmp(THREE, FixedPoint.ofInteger(2), FixedPoint.ONE));
    assertEquals(
        NonIntegral.CompareResult.ABOVE,
        NonIntegral.taylorExpCmp(THREE, FixedPoint.ofInteger(3), FixedPoint.ONE));
  }

  @Test
  void ipowRejectsLongMinValue() {
    assertThrows(
        IllegalArgumentException.class, () -> FixedPoint.ofInteger(2).ipow(Long.MIN_VALUE));
  }
}
