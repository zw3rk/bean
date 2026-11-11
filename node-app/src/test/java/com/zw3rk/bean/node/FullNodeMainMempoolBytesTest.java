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
 * The mempool byte-budget override ({@code -Dcardano.bean.mempool.bytes}) — a load-testing ops
 * knob. Unset must keep the pinned value; set must override; invalid must fail loudly.
 */
final class FullNodeMainMempoolBytesTest {

  private static final long PINNED = 24_090_112L;

  @AfterEach
  void clearProp() {
    System.clearProperty(FullNodeMain.MEMPOOL_BYTES_PROP);
  }

  @Test
  void unsetKeepsThePinnedValue() {
    System.clearProperty(FullNodeMain.MEMPOOL_BYTES_PROP);
    assertEquals(PINNED, FullNodeMain.overriddenMempoolBytes(PINNED));
  }

  @Test
  void blankKeepsThePinnedValue() {
    System.setProperty(FullNodeMain.MEMPOOL_BYTES_PROP, "   ");
    assertEquals(PINNED, FullNodeMain.overriddenMempoolBytes(PINNED));
  }

  @Test
  void setOverridesTheBudget() {
    System.setProperty(FullNodeMain.MEMPOOL_BYTES_PROP, String.valueOf(128L << 20));
    assertEquals(128L << 20, FullNodeMain.overriddenMempoolBytes(PINNED));
  }

  @Test
  void nonPositiveFailsLoudly() {
    System.setProperty(FullNodeMain.MEMPOOL_BYTES_PROP, "0");
    assertThrows(IllegalArgumentException.class, () -> FullNodeMain.overriddenMempoolBytes(PINNED));
    System.setProperty(FullNodeMain.MEMPOOL_BYTES_PROP, "-5");
    assertThrows(IllegalArgumentException.class, () -> FullNodeMain.overriddenMempoolBytes(PINNED));
  }
}
