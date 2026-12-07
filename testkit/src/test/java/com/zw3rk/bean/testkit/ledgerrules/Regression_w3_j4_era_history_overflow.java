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
package com.zw3rk.bean.testkit.ledgerrules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

/** AD178: epoch arithmetic on huge u64 fixture values is a fixture-format error, not a wrap. */
final class Regression_w3_j4_era_history_overflow {

  private static LedgerFixture.EraHistory history(long startEpoch) {
    LedgerFixture.Era era =
        new LedgerFixture.Era(
            new LedgerFixture.Bound(0, 0, startEpoch), null, 100, 1000, "Conway");
    return new LedgerFixture.EraHistory(10, List.of(era));
  }

  // AD178 (+): ordinary values are exact.
  @Test
  void ordinaryEpochArithmeticIsExact() {
    LedgerFixture.EraHistory h = history(5);
    assertEquals(7, h.epochOfSlot(250));
    assertEquals(300, h.horizonEndSlot(250));
  }

  // AD178 (-): a start epoch near Long.MAX wraps nowhere; both methods refuse.
  @Test
  void hugeStartEpochIsRefused() {
    LedgerFixture.EraHistory h = history(Long.MAX_VALUE - 10);
    assertThrows(IllegalArgumentException.class, () -> h.epochOfSlot(100_000));
    assertThrows(IllegalArgumentException.class, () -> h.horizonEndSlot(100_000));
  }
}
