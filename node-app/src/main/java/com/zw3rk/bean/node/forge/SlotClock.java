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
package com.zw3rk.bean.node.forge;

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

  /** The slot containing {@code time} (floored). Assumes {@code time ≥ systemStart}. */
  public long slotAt(Instant time) {
    return Duration.between(systemStart, time).dividedBy(slotLength);
  }

  /** The instant at which {@code slot} begins — the left inverse of {@link #slotAt}. */
  public Instant startOf(long slot) {
    return systemStart.plus(slotLength.multipliedBy(slot));
  }

  /** The current slot according to {@code clock}. */
  public long currentSlot(Clock clock) {
    return slotAt(clock.instant());
  }
}
