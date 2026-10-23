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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * CON-2 — the wall-clock ceiling on header slots ({@link HeaderSlotBound#timely}): a header more
 * than {@link HeaderSlotBound#MAX_FUTURE_SLOT_SKEW} slots ahead of wall-clock is refused before any
 * epoch evolution, so a pre-mined future chain can neither win selection over the real-time
 * canonical chain nor evolve a validator's nonce. Both directions matter: too lenient and a
 * low-stake adversary wedges the follow on an unrecoverable future fork; too strict and bean
 * refuses headers the network accepted (a chain split). The boundary values are pinned exactly.
 */
final class Regression_sec_con2_wallclock_ceiling {

  @Test
  void theSkewBoundIsInclusiveAndRejectsAboveIt() {
    long wallClock = 10_000_000L;
    assertTrue(
        HeaderSlotBound.timely(wallClock + HeaderSlotBound.MAX_FUTURE_SLOT_SKEW, wallClock),
        "a header exactly at the skew bound is permitted");
    assertFalse(
        HeaderSlotBound.timely(wallClock + HeaderSlotBound.MAX_FUTURE_SLOT_SKEW + 1, wallClock),
        "one slot beyond the skew bound is refused");
  }

  @Test
  void pastAndPresentSlotsAreAlwaysTimely() {
    long wallClock = 10_000_000L;
    assertTrue(HeaderSlotBound.timely(wallClock, wallClock), "the wall-clock slot itself passes");
    assertTrue(HeaderSlotBound.timely(0, wallClock), "genesis is timely at any wall clock");
    assertTrue(HeaderSlotBound.timely(wallClock - 1, wallClock), "a past slot is always timely");
  }

  @Test
  void aFarFuturePremineIsRefused() {
    // The finding's shape: a 50-day-per-hop chain (inside the per-hop bound) hundreds of slots
    // ahead of wall-clock must not reach a validator.
    long wallClock = 10_000_000L;
    assertFalse(
        HeaderSlotBound.timely(wallClock + 4_320_000L, wallClock),
        "a 50-day pre-mine is refused even though the per-hop bound would admit it");
    assertFalse(HeaderSlotBound.timely(Long.MAX_VALUE, wallClock), "the extreme slot is refused");
  }

  @Test
  void anUnknownClockFailsOpenAndANegativeSlotFailsClosed() {
    assertTrue(
        HeaderSlotBound.timely(10_000_000L, -1),
        "without a wired clock the ceiling fails open (today's acceptance)");
    assertTrue(
        HeaderSlotBound.timely(10_000_000L, Long.MIN_VALUE),
        "any negative clock reading fails open");
    assertFalse(
        HeaderSlotBound.timely(-1, 10_000_000L), "a negative header slot is refused regardless");
  }
}
