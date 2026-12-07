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

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

/**
 * Slot ↔ wall-clock arithmetic. Post-Byron Cardano (Shelley onward, so all of Preview) uses a
 * 1-second slot, counted from the chain's system start; cardano-bean never implements Byron, so the
 * mapping is a single linear segment.
 */
final class SlotClockTest {

  // A stand-in system start; the exact instant is irrelevant to the arithmetic.
  private static final Instant START = Instant.parse("2022-10-25T00:00:00Z");
  private static final SlotClock CLOCK = new SlotClock(START, Duration.ofSeconds(1));

  @Test
  void slotAtFloorsToTheSlotBoundary() {
    assertEquals(0, CLOCK.slotAt(START));
    assertEquals(0, CLOCK.slotAt(START.plusMillis(999)), "mid-slot still belongs to the slot");
    assertEquals(1, CLOCK.slotAt(START.plusSeconds(1)));
    assertEquals(42, CLOCK.slotAt(START.plusSeconds(42)));
    assertEquals(86_400, CLOCK.slotAt(START.plusSeconds(86_400)));
  }

  @Test
  void startOfIsTheLeftInverseOfSlotAt() {
    assertEquals(START, CLOCK.startOf(0));
    assertEquals(START.plusSeconds(5), CLOCK.startOf(5));
    for (long slot : new long[] {0, 1, 42, 86_400, 1_000_000}) {
      assertEquals(slot, CLOCK.slotAt(CLOCK.startOf(slot)), "round-trip at slot " + slot);
    }
  }

  @Test
  void slotAtClampsAPreSystemStartTimeToSlotZero() {
    // C-HIGH-04: clock skew (or a misconfigured genesis) can put "now" before systemStart. The
    // unguarded division yielded a NEGATIVE slot, which propagates to epochOf → a negative epoch;
    // slot 0 is the correct floor — the counterpart of startOf's slot < 0 guard.
    assertEquals(0, CLOCK.slotAt(START.minusMillis(1)));
    assertEquals(0, CLOCK.slotAt(START.minusSeconds(3_600)));
  }

  @Test
  void currentSlotReadsTheClock() {
    Clock fixed = Clock.fixed(START.plusSeconds(100), ZoneOffset.UTC);
    assertEquals(100, CLOCK.currentSlot(fixed));
  }

  @Test
  void respectsANonUnitSlotLength() {
    SlotClock twentySecond = new SlotClock(START, Duration.ofSeconds(20));
    assertEquals(0, twentySecond.slotAt(START.plusSeconds(19)));
    assertEquals(1, twentySecond.slotAt(START.plusSeconds(20)));
    assertEquals(5, twentySecond.slotAt(START.plusSeconds(100)));
    assertEquals(START.plusSeconds(40), twentySecond.startOf(2));
  }

  /** AD149: a zero/negative/null slot length is refused at construction; positive still works. */
  @Test
  void ad149_nonPositiveSlotLengthIsRefused() {
    for (Duration bad : new Duration[] {Duration.ZERO, Duration.ofSeconds(-1), null}) {
      org.junit.jupiter.api.Assertions.assertThrows(
          IllegalArgumentException.class, () -> new SlotClock(START, bad));
    }
    assertEquals(3, new SlotClock(START, Duration.ofMillis(500)).slotAt(START.plusMillis(1_600)));
  }
}
