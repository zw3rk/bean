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

import org.junit.jupiter.api.Test;

/** The producer caught-up gate ({@link ForgeSyncGate}) — lead only when level with the network. */
final class ForgeSyncGateTest {

  private static final long MAX = ForgeSyncGate.MAX_SLOTS_BEHIND;

  @Test
  void caughtUpWhenLevelWithTheNetworkTip() {
    assertTrue(ForgeSyncGate.caughtUp(115_194_538L, 115_194_538L, MAX), "tip == network tip");
    assertTrue(ForgeSyncGate.caughtUp(200L, 100L, MAX), "ahead of the announced tip is caught up");
  }

  @Test
  void caughtUpWithinTheToleranceButNotBeyond() {
    assertTrue(ForgeSyncGate.caughtUp(100L, 100L + MAX, MAX), "exactly MAX behind still leads");
    assertFalse(ForgeSyncGate.caughtUp(100L, 100L + MAX + 1, MAX), "one past MAX must skip");
  }

  @Test
  void behindNetworkTipSkips_theObservedOrphanScenario() {
    // The redeploy orphan: bean forged at slot 115194538 on a tip of 115194396 — 142 slots behind.
    assertFalse(
        ForgeSyncGate.caughtUp(115_194_396L, 115_194_538L, MAX),
        "142 slots behind the network tip must not lead (the catch-up orphan)");
  }

  @Test
  void unknownNetworkTipFailsOpen() {
    // No peer announcement yet (Long.MIN_VALUE) ⇒ no evidence we are behind ⇒ never block forging.
    assertTrue(
        ForgeSyncGate.caughtUp(115_194_538L, Long.MIN_VALUE, MAX), "unknown tip ⇒ caught up");
  }

  @Test
  void noLocalTipButKnownNetworkIsBehind() {
    // Genesis / no adopted tip while the network is at slot 100 ⇒ we are behind (and must not
    // underflow the subtraction into a false "caught up").
    assertFalse(
        ForgeSyncGate.caughtUp(Long.MIN_VALUE, 100L, MAX), "no tip vs a live network ⇒ behind");
  }
}
