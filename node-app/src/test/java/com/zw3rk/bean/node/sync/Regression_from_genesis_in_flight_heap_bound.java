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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Release item 2 (mainnet from genesis on a 16 GB host, 2026-11-21): the peer sync bounded the
 * units in flight by the connection count only, 3 × 64 + 2 = 194 units of 1000 blocks, and died
 * with {@code OutOfMemoryError: Java heap space} at {@code -Xmx8g} in Alonzo. The bound must also
 * keep that many units of full blocks within half the heap.
 */
final class Regression_from_genesis_in_flight_heap_bound {

  private static final long GIB = 1L << 30;

  @Test
  void anEightGigabyteHeapHoldsAtMostHalfItsSizeInFullUnits() {
    int units = FromGenesisSync.inFlightUnits(64, 1000, 8 * GIB);
    assertTrue(units < 194, "the connection bound alone is 194, got " + units);
    assertTrue(
        units * 1000L * FromGenesisSync.MAX_BLOCK_BYTES <= 4 * GIB,
        units + " units of full blocks exceed half of the heap");
  }

  @Test
  void aLargeHeapKeepsTheConnectionBound() {
    assertEquals(194, FromGenesisSync.inFlightUnits(64, 1000, 64 * GIB));
    assertEquals(14, FromGenesisSync.inFlightUnits(4, 1000, 64 * GIB));
  }

  @Test
  void neverFewerThanTwoUnits() {
    assertEquals(2, FromGenesisSync.inFlightUnits(64, 1000, 64L << 20));
  }
}
