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

/** AD192: {@code percentile(NaN)} is refused like any other out-of-range quantile. */
final class Regression_w3_j4_cdf_percentile_nan {

  // AD192 (+): in-range quantiles are unchanged.
  @Test
  void inRangeQuantilesStillWork() {
    Cdf c = Cdf.of(new long[] {1, 2, 3, 4, 5});
    assertEquals(1.0, c.percentile(0.0));
    assertEquals(5.0, c.percentile(1.0));
    assertEquals(3.0, c.percentile(0.5));
  }

  // AD192 (-): NaN, infinities and out-of-range values throw.
  @Test
  void nanAndOutOfRangeAreRefused() {
    Cdf c = Cdf.of(new long[] {1, 2, 3, 4, 5});
    for (double q : new double[] {Double.NaN, -0.1, 1.1, Double.POSITIVE_INFINITY}) {
      assertThrows(IllegalArgumentException.class, () -> c.percentile(q));
    }
  }
}
