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
}
