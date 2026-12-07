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

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * Maps wall-clock time to Praos slot numbers and back. Because cardano-bean never implements Byron,
 * the mapping is a single linear segment from the chain's {@code systemStart} at a fixed {@code
 * slotLength} (1 second for Shelley onward, hence all of Preview): {@code slot = ⌊(t − systemStart)
 * / slotLength⌋}.
 *
 * <p>The forge driver uses this to know which slot to forge now and when the next slot begins; a
 * header validator can use it to reject blocks dated implausibly far in the future. Time is read
 * through an injected {@link Clock} so the behaviour is deterministic under test.
 */
public record SlotClock(Instant systemStart, Duration slotLength) {

  /** AD149: a zero or negative slot length would divide by zero / run time backwards in slotAt. */
  public SlotClock {
    if (slotLength == null || slotLength.isZero() || slotLength.isNegative()) {
      throw new IllegalArgumentException("slotLength must be positive, was " + slotLength);
    }
  }

  /**
   * The slot containing {@code time} (floored). C-HIGH-04: a {@code time} before {@code
   * systemStart} (clock skew, a misconfigured genesis) would yield a NEGATIVE slot, which
   * propagates to {@code epochOf} → a negative epoch; clamp to slot 0, the floor of the chain —
   * the counterpart of {@link #startOf}'s {@code slot < 0} guard.
   */
  public long slotAt(Instant time) {
    if (time.isBefore(systemStart)) {
      return 0;
    }
    return Duration.between(systemStart, time).dividedBy(slotLength);
  }

  /**
   * The instant at which {@code slot} begins — the left inverse of {@link #slotAt}. L-12: an absurd
   * slot would overflow {@code Duration.multipliedBy} (ArithmeticException) or {@code Instant.plus}
   * (out of Instant's range); guard so a hostile/garbage slot yields a clamped far-future instant
   * rather than an uncaught exception on the header path.
   */
  public Instant startOf(long slot) {
    if (slot < 0) {
      throw new IllegalArgumentException("slot must be non-negative, got " + slot);
    }
    try {
      return systemStart.plus(slotLength.multipliedBy(slot));
    } catch (ArithmeticException | java.time.DateTimeException overflow) {
      return Instant.MAX; // unrepresentably far in the future — treat as "beyond any real block"
    }
  }

  /** The current slot according to {@code clock}. */
  public long currentSlot(Clock clock) {
    return slotAt(clock.instant());
  }
}
