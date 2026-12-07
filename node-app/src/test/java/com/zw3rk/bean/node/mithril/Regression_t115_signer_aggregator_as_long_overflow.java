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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

/**
 * T115 (S8-R7-C3): {@code asLong} must not let a {@code BigDecimal} wrap modulo 2^64 (so
 * 2^64&nbsp;+&nbsp;100 can no longer slip past the {@code [0, 1_000_000]} bound on {@code m}) nor
 * let a {@code Double} at or above 2^63 saturate to {@code Long.MAX_VALUE}. Exact integers still
 * convert; since CN137 an integral decimal spelling ({@code 200.0}) is refused like serde u64.
 */
final class Regression_t115_signer_aggregator_as_long_overflow {

  private static long asLong(Object o) {
    try {
      Method m =
          SignerAggregatorClient.class.getDeclaredMethod("asLong", Object.class, String.class);
      m.setAccessible(true);
      return (long) m.invoke(null, o, "m");
    } catch (InvocationTargetException e) {
      Throwable cause = e.getCause();
      if (cause instanceof RuntimeException re) {
        throw re;
      }
      if (cause instanceof Error er) {
        throw er;
      }
      throw new RuntimeException(cause);
    } catch (ReflectiveOperationException e) {
      throw new RuntimeException(e);
    }
  }

  @Test
  void exactValuesStillConvert() {
    assertEquals(5L, asLong(5L));
    assertEquals(5L, asLong(new BigDecimal("5")));
    // CN137 (owner-approved): serde u64 refuses any fraction/exponent spelling, even when whole.
    assertThrows(IllegalArgumentException.class, () -> asLong(new BigDecimal("200.0")));
    assertThrows(IllegalArgumentException.class, () -> asLong(5.0d));
  }

  @Test
  void cn137_decimalSpellingsOfIntegersAreRefusedExactIntegersAccepted() {
    Object parsed = com.zw3rk.bean.diagnostics.json.DiagnosticsJson.parse("[1500000.0, 200.0, 1e3, 1500000]");
    java.util.List<?> l = (java.util.List<?>) parsed;
    assertThrows(IllegalArgumentException.class, () -> asLong(l.get(0)));
    assertThrows(IllegalArgumentException.class, () -> asLong(l.get(1)));
    assertThrows(IllegalArgumentException.class, () -> asLong(l.get(2)));
    assertEquals(1_500_000L, asLong(l.get(3)));
  }

  @Test
  void bigDecimalWrapIsRejected() {
    // 2^64 + 100 wraps to 100 under BigDecimal.longValue() — must not convert at all.
    assertThrows(
        IllegalArgumentException.class, () -> asLong(new BigDecimal("18446744073709551716")));
    assertThrows(IllegalArgumentException.class, () -> asLong(new BigDecimal("5.5")));
  }

  @Test
  void outOfRangeDoublesAreRejected() {
    assertThrows(IllegalArgumentException.class, () -> asLong(0x1p63)); // exactly 2^63
    assertThrows(IllegalArgumentException.class, () -> asLong(1e19));
    assertThrows(IllegalArgumentException.class, () -> asLong(Double.NaN));
    assertThrows(IllegalArgumentException.class, () -> asLong(Double.POSITIVE_INFINITY));
    assertThrows(IllegalArgumentException.class, () -> asLong("5"));
  }
}
