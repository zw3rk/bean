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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** Unit tests for {@link SealPolicy}: the seal decision and the {@code --immutable-chunk} parse. */
class SealPolicyTest {

  private static final long PREVIEW_EPOCH = 86_400;

  // ---- shouldSeal
  // --------------------------------------------------------------------------------

  @Test
  void neverSealsAnEmptySegment() {
    SealPolicy p = new SealPolicy(10, 5, PREVIEW_EPOCH);
    assertFalse(p.shouldSeal(0, 0, 1_000_000), "an empty segment must never seal");
  }

  @Test
  void sealsAtTheByteBudget() {
    SealPolicy p = new SealPolicy(1_000, 0, 0);
    assertFalse(p.shouldSeal(999, 0, 100));
    assertTrue(p.shouldSeal(1_000, 0, 100));
    assertTrue(p.shouldSeal(1_500, 0, 100));
  }

  @Test
  void sealsAtTheSpan() {
    SealPolicy p = new SealPolicy(Long.MAX_VALUE, 100, 0);
    assertFalse(p.shouldSeal(1, 1_000, 1_099), "99 slots span — not yet");
    assertTrue(p.shouldSeal(1, 1_000, 1_100), "100 slots span — seal");
  }

  @Test
  void sealsAtTheEpochBoundary() {
    SealPolicy p = new SealPolicy(Long.MAX_VALUE, 0, PREVIEW_EPOCH);
    // first block in epoch 1 (slot 90000); same-epoch block does not seal, next-epoch does.
    assertFalse(p.shouldSeal(1, 90_000, 100_000), "still epoch 1");
    assertTrue(p.shouldSeal(1, 90_000, 2 * PREVIEW_EPOCH), "crossed into epoch 2 — seal");
  }

  @Test
  void defaultPolicySealsByBytesAndAtEpochBoundary() {
    SealPolicy p = SealPolicy.defaultPolicy(PREVIEW_EPOCH);
    assertEquals(SealPolicy.DEFAULT_BYTE_BUDGET, p.byteBudget());
    assertTrue(p.shouldSeal(SealPolicy.DEFAULT_BYTE_BUDGET, 0, 10), "byte budget hit");
    assertTrue(p.shouldSeal(1, 0, PREVIEW_EPOCH), "epoch boundary crossed");
    assertFalse(p.shouldSeal(1, 0, 10), "small + same epoch ⇒ keep filling");
  }

  @Test
  void unlimitedNeverSeals() {
    SealPolicy p = SealPolicy.unlimited();
    assertFalse(p.shouldSeal(Long.MAX_VALUE - 1, 0, Long.MAX_VALUE - 1));
  }

  // ---- parse
  // -------------------------------------------------------------------------------------

  @Test
  void parsesByteSizes() {
    assertEquals(512L << 20, SealPolicy.parse("512MB", PREVIEW_EPOCH).byteBudget());
    assertEquals(1L << 30, SealPolicy.parse("1gb", PREVIEW_EPOCH).byteBudget());
    assertEquals(256L << 20, SealPolicy.parse("256MB", PREVIEW_EPOCH).byteBudget());
    assertEquals(0, SealPolicy.parse("512MB", PREVIEW_EPOCH).spanSlots(), "byte spec ⇒ no span");
  }

  @Test
  void parsesSpans() {
    assertEquals(234, SealPolicy.parse("234slots", PREVIEW_EPOCH).spanSlots());
    assertEquals(PREVIEW_EPOCH, SealPolicy.parse("1epoch", PREVIEW_EPOCH).spanSlots());
    assertEquals(2 * PREVIEW_EPOCH, SealPolicy.parse("2epochs", PREVIEW_EPOCH).spanSlots());
    assertEquals(6 * 3_600, SealPolicy.parse("6h", PREVIEW_EPOCH).spanSlots());
    assertEquals(Long.MAX_VALUE, SealPolicy.parse("234slots", PREVIEW_EPOCH).byteBudget());
  }

  @Test
  void rejectsMalformedAndEpochWithoutLength() {
    for (String bad : new String[] {"", "512", "xyz", "-1MB", "512tb", "1.5GB"}) {
      assertThrows(
          IllegalArgumentException.class,
          () -> SealPolicy.parse(bad, PREVIEW_EPOCH),
          "should reject '" + bad + "'");
    }
    assertThrows(IllegalArgumentException.class, () -> SealPolicy.parse("1epoch", 0));
    assertThrows(IllegalArgumentException.class, () -> SealPolicy.parse(null, PREVIEW_EPOCH));
  }
}
