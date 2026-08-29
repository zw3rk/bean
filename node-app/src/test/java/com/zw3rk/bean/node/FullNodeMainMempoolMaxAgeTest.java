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
 * The mempool age backstop ({@code -Dcardano.bean.mempool.maxAgeSlots}), mirroring {@link
 * FullNodeMainMempoolTxCountTest}.
 *
 * <p>Why this knob exists (measured on magic-164, 2026-08-29): the tx-count shed-cap sheds only
 * NON-local transactions — a local-origin transaction is never shed to make room. Under an
 * all-local submission flood the pool filled to its 10,000 cap with nothing but local transactions,
 * so every subsequent admit found no eligible victim and was rejected:
 *
 * <pre>
 *   [n2c-submit] REJECTED: mempool tx-count budget exceeded (10000);
 *                          no non-local transaction available to shed
 * </pre>
 *
 * <p>That rejected RELAYED transactions too, so the node stopped accepting anything at all, and
 * {@code Mempool.maxAgeSlots} defaults to 0 (disabled — "keeps all"), so nothing ever aged out. The
 * pool was measured wedged at {@code kept=10000 dropped=0} indefinitely; the only drain left was
 * the node forging its own blocks. This property wires the ALREADY-EXISTING {@link
 * com.zw3rk.bean.ledger.conway.Mempool#setMaxAgeSlots(long)} — which until now had no
 * production caller — so an operator can bound how long a transaction may sit before the age
 * backstop drops it.
 *
 * <p>Default stays 0 (disabled, unchanged behaviour): this is a backstop, not a policy change, and
 * turning it on by default would silently start dropping transactions on every existing deployment.
 */
final class FullNodeMainMempoolMaxAgeTest {

  @AfterEach
  void clearProp() {
    System.clearProperty(FullNodeMain.MEMPOOL_MAX_AGE_SLOTS_PROP);
  }

  @Test
  void unsetKeepsTheBackstopDisabled() {
    System.clearProperty(FullNodeMain.MEMPOOL_MAX_AGE_SLOTS_PROP);
    assertEquals(0, FullNodeMain.overriddenMempoolMaxAgeSlots());
  }

  @Test
  void blankKeepsTheBackstopDisabled() {
    System.setProperty(FullNodeMain.MEMPOOL_MAX_AGE_SLOTS_PROP, "   ");
    assertEquals(0, FullNodeMain.overriddenMempoolMaxAgeSlots());
  }

  @Test
  void setEnablesTheBackstop() {
    System.setProperty(FullNodeMain.MEMPOOL_MAX_AGE_SLOTS_PROP, "3600");
    assertEquals(3_600L, FullNodeMain.overriddenMempoolMaxAgeSlots());
  }

  @Test
  void surroundingWhitespaceIsTolerated() {
    System.setProperty(FullNodeMain.MEMPOOL_MAX_AGE_SLOTS_PROP, "  900  ");
    assertEquals(900L, FullNodeMain.overriddenMempoolMaxAgeSlots());
  }

  @Test
  void nonPositiveFailsLoudly() {
    System.setProperty(FullNodeMain.MEMPOOL_MAX_AGE_SLOTS_PROP, "0");
    assertThrows(IllegalArgumentException.class, FullNodeMain::overriddenMempoolMaxAgeSlots);
    System.setProperty(FullNodeMain.MEMPOOL_MAX_AGE_SLOTS_PROP, "-5");
    assertThrows(IllegalArgumentException.class, FullNodeMain::overriddenMempoolMaxAgeSlots);
  }

  @Test
  void nonNumericFailsLoudly() {
    System.setProperty(FullNodeMain.MEMPOOL_MAX_AGE_SLOTS_PROP, "later");
    assertThrows(NumberFormatException.class, FullNodeMain::overriddenMempoolMaxAgeSlots);
  }
}
