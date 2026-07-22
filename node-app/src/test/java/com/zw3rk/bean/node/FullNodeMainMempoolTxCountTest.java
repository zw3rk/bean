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
 * Fix 2 (RCA {@code lode/research/consensus/2026-07-22-leios-sustained-load-tip-wedge.md} §6): the
 * mempool tx-count shed-cap override ({@code -Dcardano.bean.mempool.txcount}) — an ops/stress-test
 * knob, mirroring {@link FullNodeMainMempoolBytesTest}. Unset must keep the cap disabled (0,
 * unbounded by count — the unchanged pre-Fix-2 behaviour, bounded only by the byte cap); set must
 * enable it; invalid must fail loudly.
 */
final class FullNodeMainMempoolTxCountTest {

  @AfterEach
  void clearProp() {
    System.clearProperty(FullNodeMain.MEMPOOL_TXCOUNT_PROP);
  }

  @Test
  void unsetKeepsTheCapDisabled() {
    System.clearProperty(FullNodeMain.MEMPOOL_TXCOUNT_PROP);
    assertEquals(0, FullNodeMain.overriddenMempoolTxCount());
  }

  @Test
  void blankKeepsTheCapDisabled() {
    System.setProperty(FullNodeMain.MEMPOOL_TXCOUNT_PROP, "   ");
    assertEquals(0, FullNodeMain.overriddenMempoolTxCount());
  }

  @Test
  void setEnablesTheCap() {
    System.setProperty(FullNodeMain.MEMPOOL_TXCOUNT_PROP, "10000");
    assertEquals(10_000L, FullNodeMain.overriddenMempoolTxCount());
  }

  @Test
  void nonPositiveFailsLoudly() {
    System.setProperty(FullNodeMain.MEMPOOL_TXCOUNT_PROP, "0");
    assertThrows(IllegalArgumentException.class, FullNodeMain::overriddenMempoolTxCount);
    System.setProperty(FullNodeMain.MEMPOOL_TXCOUNT_PROP, "-5");
    assertThrows(IllegalArgumentException.class, FullNodeMain::overriddenMempoolTxCount);
  }
}
