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

/**
 * #69: the follow-stall watchdog. A peer can keep the mux alive (KeepAlive) while its ChainSync
 * stops serving, so the read timeout never fires and the chain tip freezes with peers still
 * "connected" (the BEAN6 4400466 stall — 6 min frozen). The watchdog fires once the tip has not
 * advanced for the stall window <em>while peers are present</em>, so the follow can force-reconnect.
 */
final class FollowStallWatchdogTest {

  private static final long STALL = 120_000; // 2 min window for the tests

  @Test
  void firesWhenTheTipIsFrozenPastTheWindowWithPeers() {
    FollowStallWatchdog wd = new FollowStallWatchdog(STALL, 5L, 0L);
    assertFalse(wd.stalled(5L, true, 60_000L), "60s frozen — within the window");
    assertFalse(wd.stalled(5L, true, 120_000L), "exactly the window — not yet");
    assertTrue(wd.stalled(5L, true, 120_001L), "one ms past the window with peers ⇒ stall");
  }

  @Test
  void tipProgressResetsTheWindow() {
    FollowStallWatchdog wd = new FollowStallWatchdog(STALL, 5L, 0L);
    assertFalse(wd.stalled(5L, true, 100_000L), "no progress yet");
    assertFalse(wd.stalled(6L, true, 110_000L), "tip advanced (version 5→6) ⇒ reset");
    assertFalse(wd.stalled(6L, true, 200_000L), "100s since the reset — within the window again");
    assertTrue(wd.stalled(6L, true, 230_001L), "now past the window from the new baseline ⇒ stall");
  }

  @Test
  void neverFiresWithoutPeers() {
    // No peers ⇒ a frozen tip is "nothing to follow", not a stall (genesis / disconnected) — never
    // force a reconnect there.
    FollowStallWatchdog wd = new FollowStallWatchdog(STALL, 5L, 0L);
    assertFalse(wd.stalled(5L, false, 1_000_000L), "no peers ⇒ never a stall");
  }

  @Test
  void doesNotHammer_resetsAfterFiring() {
    FollowStallWatchdog wd = new FollowStallWatchdog(STALL, 5L, 0L);
    assertTrue(wd.stalled(5L, true, 120_001L), "first fire past the window");
    assertFalse(wd.stalled(5L, true, 180_000L), "does not refire immediately (window restarts)");
    assertTrue(wd.stalled(5L, true, 240_002L), "fires again only after another full window");
  }
}
