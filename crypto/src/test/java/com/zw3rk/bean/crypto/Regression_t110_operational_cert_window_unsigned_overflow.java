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
package com.zw3rk.bean.crypto;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * T110 (S1-R7-C1): {@code OperationalCert.withinWindow} must return {@code false} when {@code
 * kesPeriod + maxEvolutions} wraps unsigned — matching upstream cardano-ledger ({@code OCert.hs}
 * Word arithmetic {@code c0 <= kp && kp < c0 + maxKESiterations}, where the wrapped end lies below
 * every in-window period) instead of treating the window as unbounded.
 */
final class Regression_t110_operational_cert_window_unsigned_overflow {

  private static OperationalCert cert(long kesPeriod) {
    return new OperationalCert(new byte[32], 0L, kesPeriod, new byte[0]);
  }

  @Test
  void wrappedWindowIsEmpty() {
    // kesPeriod = 2^64 - 10, maxEvolutions = 62: end wraps to 52, below kesPeriod unsigned.
    OperationalCert c = cert(-10L);
    assertFalse(c.withinWindow(-5L, 62), "wrapped window must be empty, not unbounded");
    assertFalse(c.withinWindow(-10L, 62), "even the window start is out when wrapped");
    assertFalse(c.withinWindow(51L, 62), "the wrapped end does not reopen the window");
  }

  @Test
  void ordinaryWindowIsHalfOpen() {
    OperationalCert c = cert(100L);
    assertFalse(c.withinWindow(99L, 62));
    assertTrue(c.withinWindow(100L, 62));
    assertTrue(c.withinWindow(161L, 62));
    assertFalse(c.withinWindow(162L, 62));
  }
}
