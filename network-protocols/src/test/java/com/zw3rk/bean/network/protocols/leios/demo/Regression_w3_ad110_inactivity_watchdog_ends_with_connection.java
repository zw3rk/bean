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
package com.zw3rk.bean.network.protocols.leios.demo;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * AD110: the per-connection inactivity watchdog is woken (interrupted) when its connection ends, so
 * it neither lingers asleep nor reports the dead connection as half-quiet and re-closes the mux.
 */
final class Regression_w3_ad110_inactivity_watchdog_ends_with_connection {

  // (-) and regression: interrupted while asleep => exits, no halfQuiet, mux not closed.
  @Test
  @Timeout(30)
  void interruptedWatchdogExitsWithoutReportingHalfQuiet() throws Exception {
    LeiosEbFollower.NotifyActivity activity = new LeiosEbFollower.NotifyActivity("t");
    AtomicBoolean closed = new AtomicBoolean();
    Thread w =
        LeiosEbFollower.startInactivityWatchdog(
            () -> true, 60_000, 1, activity, () -> closed.set(true), (t, e) -> {});
    Thread.sleep(50);
    w.interrupt();
    w.join(5_000);
    assertFalse(w.isAlive());
    assertFalse(activity.halfQuiet.get());
    assertFalse(closed.get());
  }

  // (+): a genuinely silent connection is still closed and flagged half-quiet.
  @Test
  @Timeout(30)
  void silentConnectionStillFiresTheWatchdog() throws Exception {
    LeiosEbFollower.NotifyActivity activity = new LeiosEbFollower.NotifyActivity("t");
    AtomicBoolean closed = new AtomicBoolean();
    Thread w =
        LeiosEbFollower.startInactivityWatchdog(
            () -> true, 10, 20, activity, () -> closed.set(true), (t, e) -> {});
    w.join(10_000);
    assertTrue(activity.halfQuiet.get());
    assertTrue(closed.get());
  }
}
