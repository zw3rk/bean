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
package com.zw3rk.bean.observability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * The {@link Cdf} dispersion summary — the shared statistics primitive used by both the live
 * metrics aggregator and the offline {@code bean-perf} analyser
 * (lode/plan/live-performance-framework.md §8 A1). Percentiles use the standard R-7 / numpy
 * linear-interpolation method so the values are well-defined and machine-comparable.
 */
final class CdfTest {

  private static final double EPS = 1e-9;

  @Test
  void tenSamplesLinearInterpolation() {
    // Samples 1..10 — R-7: median 5.5, p90 9.1, p99 9.91; MAD of |x-5.5| is 2.5.
    Cdf c = Cdf.of(new long[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10});
    assertEquals(10, c.count());
    assertEquals(1.0, c.min(), EPS);
    assertEquals(10.0, c.max(), EPS);
    assertEquals(5.5, c.mean(), EPS);
    assertEquals(5.5, c.p50(), EPS);
    assertEquals(9.1, c.p90(), EPS);
    assertEquals(9.91, c.p99(), EPS);
    assertEquals(2.5, c.mad(), EPS);
  }

  @Test
  void percentileMethodMatchesNamedAccessors() {
    Cdf c = Cdf.of(new long[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10});
    assertEquals(c.p50(), c.percentile(0.50), EPS);
    assertEquals(c.p90(), c.percentile(0.90), EPS);
    assertEquals(c.p99(), c.percentile(0.99), EPS);
    assertEquals(c.min(), c.percentile(0.0), EPS);
    assertEquals(c.max(), c.percentile(1.0), EPS);
  }

  @Test
  void unsortedInputIsHandled() {
    Cdf c = Cdf.of(new long[] {10, 1, 7, 3, 5, 9, 2, 8, 4, 6});
    assertEquals(5.5, c.p50(), EPS);
    assertEquals(9.1, c.p90(), EPS);
  }

  @Test
  void singleSample() {
    Cdf c = Cdf.of(new long[] {42});
    assertEquals(1, c.count());
    assertEquals(42.0, c.min(), EPS);
    assertEquals(42.0, c.max(), EPS);
    assertEquals(42.0, c.p50(), EPS);
    assertEquals(42.0, c.p99(), EPS);
    assertEquals(0.0, c.mad(), EPS);
  }

  @Test
  void emptyIsAllZeroWithZeroCount() {
    Cdf c = Cdf.of(new long[] {});
    assertEquals(0, c.count());
    assertEquals(0.0, c.p50(), EPS);
    assertEquals(0.0, c.p99(), EPS);
    assertEquals(0.0, c.mad(), EPS);
    assertEquals(Cdf.EMPTY, c);
  }

  @Test
  void percentileArgumentIsRangeChecked() {
    Cdf c = Cdf.of(new long[] {1, 2, 3});
    assertThrows(IllegalArgumentException.class, () -> c.percentile(-0.1));
    assertThrows(IllegalArgumentException.class, () -> c.percentile(1.1));
  }

  // ---- O4 (adversarial review 2026-09-08): long arithmetic must not overflow -----------------
  // The mean accumulated its samples into a `long`, and the R-7 interpolation evaluated
  // `s[hi] - s[lo]` as a long subtraction. Both wrap for legal samples at the extremes of the
  // domain, turning a valid summary into a sign-flipped nonsense value. These are the two
  // documented reproductions, each paired with an ordinary-magnitude control.

  @Test
  void meanOfTwoMaximumSamplesDoesNotOverflow() {
    Cdf c = Cdf.of(new long[] {Long.MAX_VALUE, Long.MAX_VALUE});
    assertEquals((double) Long.MAX_VALUE, c.mean(), Math.ulp((double) Long.MAX_VALUE));
  }

  @Test
  void medianAcrossTheSignedRangeDoesNotOverflow() {
    Cdf c = Cdf.of(new long[] {Long.MIN_VALUE, Long.MAX_VALUE});
    // R-7 with n=2, q=0.5 interpolates exactly halfway: (MIN + MAX) / 2 == -0.5.
    assertEquals(-0.5, c.p50(), 1.0);
    // The defect returned approximately Long.MIN_VALUE; anything of that magnitude is wrong.
    assertTrue(c.p50() > (double) Long.MIN_VALUE / 2, "median must lie inside the sample range");
    assertTrue(c.p50() < (double) Long.MAX_VALUE / 2, "median must lie inside the sample range");
  }

  @Test
  void meanOfManyLargeSamplesStaysInsideTheSampleRange() {
    long[] s = new long[64];
    Arrays.fill(s, Long.MAX_VALUE / 2);
    Cdf c = Cdf.of(s);
    assertEquals((double) (Long.MAX_VALUE / 2), c.mean(), 1024.0);
  }

  @Test
  void ordinaryMagnitudesAreUnchanged() {
    Cdf c = Cdf.of(new long[] {2, 4});
    assertEquals(3.0, c.mean(), EPS);
    assertEquals(3.0, c.p50(), EPS);
  }
}
