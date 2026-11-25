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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * M3 (round-9 review): the back-pressure park budget ({@code
 * -Dcardano.bean.mempool.backpressureWaitMillis}) — how long one parked admission waits for space
 * in total, across wakes. Unset means no time limit (which matches upstream's blocking {@code
 * addTxs}); set bounds the park with a {@code RESOURCE} reject naming the timeout.
 */
final class FullNodeMainMempoolBackpressureWaitTest {

  @AfterEach
  void clearProp() {
    System.clearProperty(FullNodeMain.MEMPOOL_BACKPRESSURE_WAIT_MILLIS_PROP);
  }

  @Test
  void unsetMeansNoTimeLimit() {
    System.clearProperty(FullNodeMain.MEMPOOL_BACKPRESSURE_WAIT_MILLIS_PROP);
    assertEquals(0, FullNodeMain.overriddenMempoolBackpressureWaitMillis());
  }

  @Test
  void blankMeansNoTimeLimit() {
    System.setProperty(FullNodeMain.MEMPOOL_BACKPRESSURE_WAIT_MILLIS_PROP, "   ");
    assertEquals(0, FullNodeMain.overriddenMempoolBackpressureWaitMillis());
  }

  @Test
  void setBoundsThePark() {
    System.setProperty(FullNodeMain.MEMPOOL_BACKPRESSURE_WAIT_MILLIS_PROP, "7500");
    assertEquals(7_500L, FullNodeMain.overriddenMempoolBackpressureWaitMillis());
  }

  @Test
  void surroundingWhitespaceIsTolerated() {
    System.setProperty(FullNodeMain.MEMPOOL_BACKPRESSURE_WAIT_MILLIS_PROP, "  900  ");
    assertEquals(900L, FullNodeMain.overriddenMempoolBackpressureWaitMillis());
  }

  /**
   * N4 (round-9 re-review): an explicit {@code 0} is the documented "no time limit" default, not
   * a boot failure — only negative values are rejected.
   */
  @Test
  void explicitZeroMeansNoTimeLimit() {
    System.setProperty(FullNodeMain.MEMPOOL_BACKPRESSURE_WAIT_MILLIS_PROP, "0");
    assertEquals(0, FullNodeMain.overriddenMempoolBackpressureWaitMillis());
  }

  @Test
  void negativeFailsLoudly() {
    System.setProperty(FullNodeMain.MEMPOOL_BACKPRESSURE_WAIT_MILLIS_PROP, "-5");
    assertThrows(
        IllegalArgumentException.class, FullNodeMain::overriddenMempoolBackpressureWaitMillis);
  }

  @Test
  void nonNumericFailsLoudly() {
    System.setProperty(FullNodeMain.MEMPOOL_BACKPRESSURE_WAIT_MILLIS_PROP, "forever");
    assertThrows(NumberFormatException.class, FullNodeMain::overriddenMempoolBackpressureWaitMillis);
  }
}
