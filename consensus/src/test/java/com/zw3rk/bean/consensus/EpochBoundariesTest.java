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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The uniform (no-Byron-prefix) slot↔epoch mapping. */
final class EpochBoundariesTest {

  @Test
  void uniformMapsSlotsToFixedLengthEpochs() {
    EpochBoundaries preview = EpochBoundaries.uniform(86_400);
    assertEquals(0, preview.epochOf(0));
    assertEquals(0, preview.epochOf(86_399), "last slot of epoch 0");
    assertEquals(1, preview.epochOf(86_400), "first slot of epoch 1");
    assertEquals(86_400, preview.firstSlotOf(1), "firstSlotOf inverts epochOf at the boundary");
  }

  @Test
  void uniformRejectsANonPositiveEpochLength() {
    // C-MED-02: epochLength comes straight from shelley-genesis.json — untrusted config. A
    // malformed epochLength: 0 must fail fast at construction with a named cause, not surface as
    // an ArithmeticException (divide by zero) on the follow/forge thread inside epochOf.
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> EpochBoundaries.uniform(0));
    assertTrue(e.getMessage().contains("epochLength"), e.getMessage());
    assertThrows(IllegalArgumentException.class, () -> EpochBoundaries.uniform(-1));
  }
}
