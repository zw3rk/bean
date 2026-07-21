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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * The #23 shared shed switch — its engage/release transitions must be idempotent (so the follow
 * loop can call engage every fire and release every recovery tick without double-counting or
 * spurious toggles) and it must start conservative (released), so it can only ever throttle after
 * the watchdog fires.
 */
final class LivenessShedControllerTest {

  @Test
  void startsReleased() {
    LivenessShedController c = new LivenessShedController();
    assertFalse(c.shedding(), "a fresh controller never sheds until engaged");
    assertEquals(0, c.engagements(), "no engagements yet");
  }

  @Test
  void engageAndReleaseAreIdempotent() {
    LivenessShedController c = new LivenessShedController();

    assertTrue(c.engage(1_000L), "first engage transitions released → shedding");
    assertTrue(c.shedding());
    assertFalse(c.engage(2_000L), "a second engage while shedding is a no-op");
    assertEquals(1, c.engagements(), "engagements counts the transition once, not every call");
    assertEquals(1_000L, c.engagedAtMillis(), "engagedAt is the first-engage instant");

    assertTrue(c.release(), "release transitions shedding → released");
    assertFalse(c.shedding());
    assertFalse(c.release(), "a second release while released is a no-op");

    assertTrue(c.engage(3_000L), "re-engage after release counts a fresh incident");
    assertEquals(2, c.engagements());
    assertEquals(3_000L, c.engagedAtMillis());
  }
}
