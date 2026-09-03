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

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * When the announcement-triggered closure ladder fires its first dial
 * ({@code -Dcardano.bean.leios.closure.announceDeferMillis}).
 *
 * <p>An announcement says an EB was announced, not that any peer holds it. Measured on magic-164,
 * a dial at announce+0..1 s is SERVED 0.3-12.8% of the time against 76-91% at +2..4 s, so the first
 * two seconds are a dead zone — but only deferring past them is an improvement if something else
 * covers that gap. Multi-peer offer intake is that something: a peer that really does hold the EB
 * that early will OFFER it, and the offer dials that peer directly. Hence a default that follows
 * the arm, and an explicit operator value that always wins over both.
 */
final class FullNodeMainAnnounceDeferTest {

  @Test
  @DisplayName("(-) unarmed and unset: announce+0, exactly today's behaviour")
  void unarmedAndUnsetIsTodaysBehaviour() {
    assertEquals(0L, FullNodeMain.announceClosureDeferMillis(null, false));
  }

  @Test
  @DisplayName("(+) armed and unset: the measured dead zone, 2000 ms")
  void armedAndUnsetDefersPastTheDeadZone() {
    assertEquals(
        FullNodeMain.ANNOUNCE_CLOSURE_DEFER_ARMED_DEFAULT_MILLIS,
        FullNodeMain.announceClosureDeferMillis(null, true));
    assertEquals(2_000L, FullNodeMain.ANNOUNCE_CLOSURE_DEFER_ARMED_DEFAULT_MILLIS);
  }

  @Test
  @DisplayName("(+) an explicit value wins over both defaults")
  void explicitValueWins() {
    assertEquals(500L, FullNodeMain.announceClosureDeferMillis("500", false));
    assertEquals(500L, FullNodeMain.announceClosureDeferMillis("500", true));
    assertEquals(0L, FullNodeMain.announceClosureDeferMillis("0", true), "0 disables the defer");
    assertEquals(750L, FullNodeMain.announceClosureDeferMillis("  750  ", true), "trimmed");
  }

  @Test
  @DisplayName("(-) a typo costs the override, never the node")
  void malformedValueFallsBackToTheDefault() {
    assertEquals(0L, FullNodeMain.announceClosureDeferMillis("two thousand", false));
    assertEquals(2_000L, FullNodeMain.announceClosureDeferMillis("two thousand", true));
    assertEquals(2_000L, FullNodeMain.announceClosureDeferMillis("-1", true), "negative is a typo");
  }
}
