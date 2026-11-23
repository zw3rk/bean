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
package com.zw3rk.bean.cbor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/**
 * GL13 (HARDEN review L1): {@link CborWriter} doubled a buffer past 1 GiB to {@code
 * Integer.MAX_VALUE} bytes, which the JVM cannot allocate ({@code OutOfMemoryError: Requested array
 * size exceeds VM limit}, the error that stopped a mainnet accounting fold at epoch 320), so a
 * payload between 1 and 2 GiB failed although it fit. The growth now stops at {@link
 * CborWriter#MAX_BUFFER}. The sizes are checked on the growth rule itself: allocating them in a
 * unit test is not affordable.
 */
final class Regression_gl13_a_buffer_grows_to_the_largest_array_the_jvm_allocates {

  private static final int GIB = 1 << 30;

  // ---- fails before the fix ------------------------------------------------------------------

  /** Doubling a 1.5 GiB buffer is capped at the largest allocatable array, not MAX_VALUE. */
  @Test
  void doublingPastOneGibStopsAtTheLargestArray() {
    assertEquals(
        CborWriter.MAX_BUFFER, CborWriter.grownCapacity(GIB + GIB / 2, GIB + GIB / 2 + 1L));
  }

  /** A payload of exactly the largest array still grows to it. */
  @Test
  void theLargestArrayItselfFits() {
    assertEquals(
        CborWriter.MAX_BUFFER, CborWriter.grownCapacity(GIB, (long) CborWriter.MAX_BUFFER));
  }

  // ---- the neighbour -------------------------------------------------------------------------

  /** Below the cap the buffer doubles, or grows to what is required when that is more. */
  @Test
  void belowTheCapTheBufferDoubles() {
    assertEquals(256, CborWriter.grownCapacity(128, 129L));
    assertEquals(1000, CborWriter.grownCapacity(128, 1000L));
    assertEquals(2 * (GIB / 2), CborWriter.grownCapacity(GIB / 2, GIB / 2 + 1L));
  }

  /** Past the largest array the writer refuses with its own exception. */
  @Test
  void pastTheLargestArrayTheWriterRefuses() {
    assertThrows(
        CborException.class,
        () -> CborWriter.grownCapacity(GIB, (long) CborWriter.MAX_BUFFER + 1L));
  }
}
