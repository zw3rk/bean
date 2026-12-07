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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** AD131: an absurd reconcile-wait property clamps instead of overflowing {@code toNanos}. */
final class Regression_w3_j4_forge_reconcile_wait {

  private String saved;

  @BeforeEach
  void save() {
    saved = System.getProperty(ForgeReconcileWait.PROPERTY);
  }

  @AfterEach
  void restore() {
    if (saved == null) {
      System.clearProperty(ForgeReconcileWait.PROPERTY);
    } else {
      System.setProperty(ForgeReconcileWait.PROPERTY, saved);
    }
  }

  // AD131 (+): an ordinary value is unchanged.
  @Test
  void ordinaryValueIsKept() {
    System.setProperty(ForgeReconcileWait.PROPERTY, "1500");
    assertEquals(1500L, ForgeReconcileWait.configuredWaitMs());
  }

  // AD131 (-/regression): Long.MAX_VALUE saturates and converts to nanos without throwing.
  @Test
  void hugeValueSaturates() {
    System.setProperty(ForgeReconcileWait.PROPERTY, Long.toString(Long.MAX_VALUE));
    long ms = ForgeReconcileWait.configuredWaitMs();
    assertEquals(ForgeReconcileWait.MAX_MS, ms);
    assertDoesNotThrow(() -> Duration.ofMillis(ms).toNanos());
    System.setProperty(ForgeReconcileWait.PROPERTY, "-5");
    assertEquals(0L, ForgeReconcileWait.configuredWaitMs());
  }
}
