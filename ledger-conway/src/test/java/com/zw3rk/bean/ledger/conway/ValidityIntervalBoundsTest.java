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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Transaction.ValidityInterval;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Pins the unsigned slot comparison behind the Alonzo replay checks: the lower bound is inclusive,
 * the upper bound exclusive, and a bound at or above 2^63 compares as an unsigned slot, never as a
 * negative long. A signed comparison would read every representable slot as expired against such a
 * bound and as started before it.
 */
final class ValidityIntervalBoundsTest {

  @Test
  void lowerBoundIsInclusiveAndUpperBoundIsExclusive() {
    ValidityInterval interval =
        new ValidityInterval(OptionalLong.of(5L), OptionalLong.of(9L));
    assertFalse(interval.hasStartedAt(4L));
    assertTrue(interval.hasStartedAt(5L));
    assertFalse(interval.hasExpiredAt(8L));
    assertTrue(interval.hasExpiredAt(9L));
  }

  @Test
  void absentBoundsNeverRefuse() {
    assertTrue(ValidityInterval.ALWAYS.hasStartedAt(0L));
    assertFalse(ValidityInterval.ALWAYS.hasExpiredAt(Long.MAX_VALUE));
    ValidityInterval noStart = new ValidityInterval(OptionalLong.empty(), OptionalLong.of(7L));
    assertTrue(noStart.hasStartedAt(0L));
    assertTrue(noStart.hasExpiredAt(7L));
    ValidityInterval noEnd = new ValidityInterval(OptionalLong.of(7L), OptionalLong.empty());
    assertTrue(noEnd.hasStartedAt(7L));
    assertFalse(noEnd.hasExpiredAt(-1L));
  }

  @Test
  void boundsAtTwoToThe63CompareUnsigned() {
    ValidityInterval interval =
        new ValidityInterval(OptionalLong.of(Long.MIN_VALUE), OptionalLong.of(Long.MIN_VALUE));
    assertTrue(interval.hasStartedAt(Long.MIN_VALUE));
    assertFalse(
        interval.hasStartedAt(Long.MAX_VALUE),
        "2^63 - 1 is before 2^63 as an unsigned slot");
    assertTrue(interval.hasExpiredAt(Long.MIN_VALUE));
    assertFalse(
        interval.hasExpiredAt(Long.MAX_VALUE),
        "2^63 - 1 is below the exclusive end 2^63 as an unsigned slot");
  }
}
