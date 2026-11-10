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

import java.math.BigDecimal;
import java.math.BigInteger;

/**
 * Exact integer reads of JSON cost-model coefficients (ZD219). A cost-model entry is an integer
 * (upstream parses it as an {@code Int64}); {@code Number.longValue()} would silently truncate a
 * fractional coefficient ({@code 197209.7} to {@code 197209}) and so change a script's cost, and
 * therefore its phase-2 verdict. Public so the boot-time genesis loaders read the same way. A
 * whole-valued decimal such as {@code 5.0} is still the integer 5. Anything fractional or outside
 * the {@code long} range is refused.
 */
public final class CostModelNumbers {

  private CostModelNumbers() {}

  /**
   * {@code n} as an exact {@code long}.
   *
   * @param what names the entry in the failure message
   * @throws IllegalArgumentException if {@code n} is fractional or does not fit a {@code long}
   */
  public static long exactLong(Number n, String what) {
    try {
      return switch (n) {
        case Long l -> l;
        case Integer i -> i;
        case Short s -> s;
        case Byte b -> b;
        case BigInteger bi -> bi.longValueExact();
        case BigDecimal bd -> bd.longValueExact();
        default -> new BigDecimal(Double.toString(n.doubleValue())).longValueExact();
      };
    } catch (ArithmeticException | NumberFormatException notExact) {
      throw new IllegalArgumentException(
          what + ": not an exact 64-bit integer (" + n + ")", notExact);
    }
  }
}
