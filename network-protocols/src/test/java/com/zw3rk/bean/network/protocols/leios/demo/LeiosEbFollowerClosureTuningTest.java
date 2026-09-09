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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The closure ladder's defer/rung schedule is operator-tunable ({@code
 * -Dcardano.bean.leios.closure.deferMillis} / {@code -Dcardano.bean.leios.closure.rungsMillis}),
 * discharging the {@code // CLAUDE: tune} marker on {@link LeiosClosurePuller#DEFER_MILLIS}. This
 * runs on the fold path (the production puller is built from it), so a malformed operator value
 * must degrade to the documented default, never to an exception.
 */
final class LeiosEbFollowerClosureTuningTest {

  @Test
  @DisplayName("(-) no property: the documented default defer")
  void missingDeferPropertyIsTheDefault() {
    assertEquals(LeiosClosurePuller.DEFER_MILLIS, LeiosEbFollower.resolveDeferMillis(null));
  }

  @Test
  @DisplayName("(+) THE OPERATOR LEVER: a valid defer override is honoured")
  void validDeferOverrideIsHonoured() {
    assertEquals(500L, LeiosEbFollower.resolveDeferMillis("500"));
  }

  @Test
  @DisplayName("(+) zero is a legitimate override (skip the defer entirely)")
  void zeroDeferIsHonoured() {
    assertEquals(0L, LeiosEbFollower.resolveDeferMillis("0"));
  }

  @Test
  @DisplayName("(-) a malformed defer value falls back to the default, never throws")
  void malformedDeferFallsBackToTheDefault() {
    assertEquals(
        LeiosClosurePuller.DEFER_MILLIS,
        assertDoesNotThrow(() -> LeiosEbFollower.resolveDeferMillis("not-a-number")));
  }

  @Test
  @DisplayName("(-) a negative defer value falls back to the default")
  void negativeDeferFallsBackToTheDefault() {
    assertEquals(LeiosClosurePuller.DEFER_MILLIS, LeiosEbFollower.resolveDeferMillis("-100"));
  }

  @Test
  @DisplayName("(-) no property: the documented default rung ladder")
  void missingRungsPropertyIsTheDefault() {
    assertArrayEquals(
        LeiosClosurePuller.RUNG_OFFSETS_MILLIS, LeiosEbFollower.resolveRungOffsetsMillis(null));
  }

  @Test
  @DisplayName("(+) THE OPERATOR LEVER: a valid rung list is honoured, in order")
  void validRungListIsHonoured() {
    assertArrayEquals(
        new long[] {0, 500, 4_000}, LeiosEbFollower.resolveRungOffsetsMillis("0, 500, 4000"));
  }

  @Test
  @DisplayName("(-) a malformed entry is skipped, never thrown — the fold path")
  void malformedRungEntryIsSkippedNotThrown() {
    long[] rungs =
        assertDoesNotThrow(
            () -> LeiosEbFollower.resolveRungOffsetsMillis("0,not-a-number,2000,,-5,3000"));
    assertArrayEquals(new long[] {0, 2_000, 3_000}, rungs);
  }

  @Test
  @DisplayName("(-) every entry malformed falls back to the default ladder")
  void allEntriesMalformedFallsBackToTheDefault() {
    assertArrayEquals(
        LeiosClosurePuller.RUNG_OFFSETS_MILLIS,
        LeiosEbFollower.resolveRungOffsetsMillis("nope, also-bad, -1"));
  }

  @Test
  @DisplayName("(-) a blank rungs property falls back to the default ladder")
  void blankRungsPropertyFallsBackToTheDefault() {
    assertArrayEquals(
        LeiosClosurePuller.RUNG_OFFSETS_MILLIS, LeiosEbFollower.resolveRungOffsetsMillis("   "));
  }

  // -----------------------------------------------------------------------------------------
  // In-window race width (-Dcardano.bean.leios.closure.raceWidth) — how many closure sources one
  // in-window rung dials at once. 1 is the documented rollback to one-source-per-rung.
  // -----------------------------------------------------------------------------------------

  @Test
  @DisplayName("(-) no property: the documented default race width")
  void missingRaceWidthPropertyIsTheDefault() {
    assertEquals(
        LeiosEbFollower.CLOSURE_RACE_WIDTH_DEFAULT, LeiosEbFollower.resolveRaceWidth(null));
  }

  @Test
  @DisplayName("(+) THE OPERATOR LEVER: a valid race width is honoured")
  void validRaceWidthIsHonoured() {
    assertEquals(12, LeiosEbFollower.resolveRaceWidth("12"));
  }

  @Test
  @DisplayName("(+) THE ROLLBACK: width 1 is honoured, not defaulted away")
  void raceWidthOneIsTheRollback() {
    assertEquals(1, LeiosEbFollower.resolveRaceWidth(" 1 "));
  }

  @Test
  @DisplayName("(-) a malformed or below-1 race width falls back to the default, never throws")
  void malformedRaceWidthFallsBackToTheDefault() {
    assertEquals(
        LeiosEbFollower.CLOSURE_RACE_WIDTH_DEFAULT,
        assertDoesNotThrow(() -> LeiosEbFollower.resolveRaceWidth("not-a-number")));
    assertEquals(LeiosEbFollower.CLOSURE_RACE_WIDTH_DEFAULT, LeiosEbFollower.resolveRaceWidth("0"));
    assertEquals(
        LeiosEbFollower.CLOSURE_RACE_WIDTH_DEFAULT, LeiosEbFollower.resolveRaceWidth("-3"));
  }
}
