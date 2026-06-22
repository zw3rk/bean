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
package com.zw3rk.bean.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.OptionalLong;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.LongRange;

/** Property-based checks for {@link RetentionPolicy}: horizon math invariants (ADR-0013). */
class RetentionPolicyProperties {

  /** The horizon is always within [0, frontier] and never exceeds the frontier. */
  @Property(tries = 500)
  void horizonIsBoundedByFrontier(
      @ForAll @LongRange(min = 0, max = 4_000_000_000L) long window,
      @ForAll @LongRange(min = 0, max = 4_000_000_000L) long frontier) {
    long h = RetentionPolicy.ofSlots(window).horizonSlot(frontier).getAsLong();
    assertTrue(h >= 0, "horizon ≥ 0");
    assertTrue(h <= frontier, "horizon ≤ frontier");
  }

  /** Advancing the frontier never lowers the horizon (older blocks only ever become prunable). */
  @Property(tries = 500)
  void horizonIsMonotoneInFrontier(
      @ForAll @LongRange(min = 0, max = 4_000_000_000L) long window,
      @ForAll @LongRange(min = 0, max = 2_000_000_000L) long frontier,
      @ForAll @LongRange(min = 0, max = 2_000_000_000L) long advance) {
    RetentionPolicy p = RetentionPolicy.ofSlots(window);
    long before = p.horizonSlot(frontier).getAsLong();
    long after = p.horizonSlot(frontier + advance).getAsLong();
    assertTrue(after >= before, "horizon monotone non-decreasing in frontier");
  }

  /** An archival policy never yields a horizon, whatever the frontier. */
  @Property(tries = 200)
  void archivalNeverPrunes(@ForAll @LongRange(min = 0, max = 4_000_000_000L) long frontier) {
    RetentionPolicy p = RetentionPolicy.none();
    assertTrue(p.archival());
    assertEquals(OptionalLong.empty(), p.horizonSlot(frontier));
  }

  /** Parsing an {@code Nslots} spec round-trips to exactly N, and is never archival. */
  @Property(tries = 300)
  void parseSlotsRoundTrips(@ForAll @LongRange(min = 0, max = 1_000_000_000L) long n) {
    RetentionPolicy p = RetentionPolicy.parse(n + "slots", 86_400, Duration.ofSeconds(1));
    assertFalse(p.archival());
    assertEquals(OptionalLong.of(n), p.windowSlots());
  }
}
