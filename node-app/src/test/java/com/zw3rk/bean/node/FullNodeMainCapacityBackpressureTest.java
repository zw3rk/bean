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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * F4: the mempool capacity-back-pressure flag ({@code
 * -Dcardano.bean.mempool.capacityBackpressure}) — an opt-in admission mode, mirroring {@link
 * FullNodeMainMempoolTxCountTest}. Unset must keep back-pressure disabled (today's evict/refuse
 * behaviour byte for byte); set to {@code true} must enable it.
 */
final class FullNodeMainCapacityBackpressureTest {

  @AfterEach
  void clearProp() {
    System.clearProperty(FullNodeMain.MEMPOOL_CAPACITY_BACKPRESSURE_PROP);
  }

  @Test
  void unsetKeepsBackpressureDisabled() {
    System.clearProperty(FullNodeMain.MEMPOOL_CAPACITY_BACKPRESSURE_PROP);
    assertFalse(FullNodeMain.overriddenMempoolCapacityBackpressure());
  }

  @Test
  void blankKeepsBackpressureDisabled() {
    System.setProperty(FullNodeMain.MEMPOOL_CAPACITY_BACKPRESSURE_PROP, "   ");
    assertFalse(FullNodeMain.overriddenMempoolCapacityBackpressure());
  }

  @Test
  void trueEnablesBackpressure() {
    System.setProperty(FullNodeMain.MEMPOOL_CAPACITY_BACKPRESSURE_PROP, "true");
    assertTrue(FullNodeMain.overriddenMempoolCapacityBackpressure());
  }

  @Test
  void falseKeepsBackpressureDisabled() {
    System.setProperty(FullNodeMain.MEMPOOL_CAPACITY_BACKPRESSURE_PROP, "false");
    assertFalse(FullNodeMain.overriddenMempoolCapacityBackpressure());
  }
}
