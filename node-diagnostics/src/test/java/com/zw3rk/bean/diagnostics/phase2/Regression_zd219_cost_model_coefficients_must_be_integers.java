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
package com.zw3rk.bean.diagnostics.phase2;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

/**
 * ZD219: a fractional cost-model coefficient is refused instead of being silently truncated by
 * {@code Number.longValue()}, which would change a script's cost and so its phase-2 verdict.
 */
final class Regression_zd219_cost_model_coefficients_must_be_integers {

  private static String alonzoFlat(String entries) {
    return "{ \"costModels\": { \"PlutusV1\": [" + entries + "] } }";
  }

  /** (-) A fractional entry in a flat array is refused. */
  @Test
  void aFractionalFlatEntryIsRefused() {
    assertThrows(
        IllegalArgumentException.class,
        () -> AlonzoGenesisCostModels.plutusV1(alonzoFlat("197209, 0.5")));
  }

  /** (-) A fractional entry in the named form is refused. */
  @Test
  void aFractionalNamedEntryIsRefused() {
    String json =
        "{ \"costModels\": { \"PlutusV1\": {"
            + " \"addInteger-cpu-arguments-intercept\": 197209.7 } } }";
    assertThrows(IllegalArgumentException.class, () -> AlonzoGenesisCostModels.plutusV1(json));
  }

  /** (+) Whole-valued entries still load, including a whole decimal such as 5.0. */
  @Test
  void integralEntriesStillLoad() {
    assertArrayEquals(
        new long[] {197209, 0, 5},
        AlonzoGenesisCostModels.plutusV1(alonzoFlat("197209, 0, 5.0")).orElseThrow());
  }

  @Test
  void exactLongAcceptsIntegersAndRefusesFractionsAndOverflow() {
    assertEquals(7L, CostModelNumbers.exactLong(7L, "x"));
    assertEquals(7L, CostModelNumbers.exactLong(new BigDecimal("7.000"), "x"));
    assertEquals(7L, CostModelNumbers.exactLong(7.0d, "x"));
    assertThrows(
        IllegalArgumentException.class, () -> CostModelNumbers.exactLong(7.5d, "x"));
    assertThrows(
        IllegalArgumentException.class,
        () -> CostModelNumbers.exactLong(new BigDecimal("1e30"), "x"));
  }
}
