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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link RetentionPolicy} — the configurable history-retention window (ADR-0013).
 * Covers the positive parse of every unit, the horizon math, and the negative (malformed-spec)
 * cases that must be rejected loudly.
 */
class RetentionPolicyTest {

  private static final Duration ONE_SECOND = Duration.ofSeconds(1);
  private static final long PREVIEW_EPOCH_SLOTS = 86_400; // Preview: 1-day epochs, 1 s slots

  private static RetentionPolicy parse(String spec) {
    return RetentionPolicy.parse(spec, PREVIEW_EPOCH_SLOTS, ONE_SECOND);
  }

  // ---- positive: each unit resolves to the right slot window -----------------------------------

  @Test
  void noneIsArchival() {
    for (String spec : new String[] {"none", "off", "0", "NONE", " none "}) {
      RetentionPolicy p = parse(spec);
      assertTrue(p.archival(), spec + " should be archival");
      assertEquals(OptionalLong.empty(), p.horizonSlot(1_000_000), spec + " never prunes");
    }
  }

  @Test
  void days() {
    assertEquals(OptionalLong.of(30L * 86_400), parse("30d").windowSlots());
    assertEquals(OptionalLong.of(14L * 86_400), parse("14days").windowSlots());
  }

  @Test
  void hours() {
    assertEquals(OptionalLong.of(48L * 3_600), parse("48h").windowSlots());
    assertEquals(OptionalLong.of(6L * 3_600), parse("6hours").windowSlots());
  }

  @Test
  void months() {
    assertEquals(OptionalLong.of(3L * 30 * 86_400), parse("3mo").windowSlots());
    assertEquals(OptionalLong.of(1L * 30 * 86_400), parse("1month").windowSlots());
  }

  @Test
  void epochs() {
    assertEquals(OptionalLong.of(5L * PREVIEW_EPOCH_SLOTS), parse("5epochs").windowSlots());
    assertEquals(OptionalLong.of(PREVIEW_EPOCH_SLOTS), parse("1epoch").windowSlots());
  }

  @Test
  void slots() {
    assertEquals(OptionalLong.of(21_600), parse("21600slots").windowSlots());
    assertEquals(OptionalLong.of(234), parse("234slot").windowSlots());
  }

  @Test
  void caseAndWhitespaceInsensitive() {
    assertEquals(OptionalLong.of(30L * 86_400), parse("  30D ").windowSlots());
  }

  // ---- positive: horizon math ------------------------------------------------------------------

  @Test
  void horizonIsFrontierMinusWindow() {
    RetentionPolicy p = RetentionPolicy.ofSlots(2_592_000); // 30 days of slots
    assertEquals(OptionalLong.of(3_000_000 - 2_592_000), p.horizonSlot(3_000_000));
  }

  @Test
  void horizonClampsToZeroWhenWindowExceedsChainAge() {
    RetentionPolicy p = RetentionPolicy.ofSlots(2_592_000);
    assertEquals(OptionalLong.of(0), p.horizonSlot(1_000_000), "window > age ⇒ prune nothing");
  }

  // ---- negative: malformed specs are rejected --------------------------------------------------

  @Test
  void rejectsMalformedSpecs() {
    for (String bad : new String[] {"", "   ", "7", "-3d", "3x", "d", "thirty days", "1.5d"}) {
      assertThrows(IllegalArgumentException.class, () -> parse(bad), "should reject '" + bad + "'");
    }
  }

  @Test
  void rejectsNull() {
    assertThrows(IllegalArgumentException.class, () -> parse(null));
  }

  @Test
  void rejectsAmountOverflow() {
    assertThrows(IllegalArgumentException.class, () -> parse("99999999999999999999d")); // > Long
    assertThrows(
        IllegalArgumentException.class, () -> parse("99999999999999999d")); // ×86400 overflows
  }

  @Test
  void rejectsEpochUnitWithoutGenesisEpochLength() {
    assertThrows(
        IllegalArgumentException.class, () -> RetentionPolicy.parse("5epochs", 0, ONE_SECOND));
  }

  @Test
  void rejectsNegativeWindow() {
    assertThrows(IllegalArgumentException.class, () -> RetentionPolicy.ofSlots(-1));
  }

  @Test
  void slotLengthScalesTimeUnits() {
    // A hypothetical 2 s slot length halves the slot count for a time window.
    RetentionPolicy p = RetentionPolicy.parse("1h", PREVIEW_EPOCH_SLOTS, Duration.ofSeconds(2));
    assertEquals(OptionalLong.of(1_800), p.windowSlots());
  }
}
