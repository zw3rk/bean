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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.function.LongUnaryOperator;
import org.junit.jupiter.api.Test;

/** The per-network epoch→first-slot map for the epoch-scoped Rich routes (increments D/E). */
final class EpochSlotsTest {

  @Test
  void mainnetByronThenShelley() {
    LongUnaryOperator m = EpochSlots.forNetwork("mainnet");
    assertEquals(0, m.applyAsLong(0), "Byron epoch 0 starts at slot 0");
    assertEquals(208 * 21_600L, m.applyAsLong(207) + 21_600L, "Byron epochs are 21600 slots");
    assertEquals(4_492_800L, m.applyAsLong(208), "Shelley starts at the known slot");
    assertEquals(4_492_800L + 432_000L, m.applyAsLong(209), "Shelley epochs are 432000 slots");
  }

  @Test
  void testnetUniform86400FromGenesis() {
    LongUnaryOperator t = EpochSlots.forNetwork("preview");
    assertEquals(0, t.applyAsLong(0));
    assertEquals(86_400L, t.applyAsLong(1));
    assertEquals(10 * 86_400L, t.applyAsLong(10));
    // Unknown / null networks default to the testnet map (never throw).
    assertEquals(86_400L, EpochSlots.forNetwork(null).applyAsLong(1));
    assertEquals(86_400L, EpochSlots.forNetwork("preprod").applyAsLong(1));
  }

  @Test
  void epochOfIsTheInverseOnMainnetAcrossTheByronShelleyBoundary() {
    LongUnaryOperator epochOf = EpochSlots.epochOfNetwork("mainnet");
    // Byron: 21600-slot epochs; the last Byron slot is still epoch 207.
    assertEquals(0, epochOf.applyAsLong(0));
    assertEquals(207, epochOf.applyAsLong(4_492_800L - 1), "last Byron slot → epoch 207");
    assertEquals(208, epochOf.applyAsLong(4_492_800L), "first Shelley slot → epoch 208");
    assertEquals(209, epochOf.applyAsLong(4_492_800L + 432_000L), "next Shelley epoch");
    assertEquals(500, epochOf.applyAsLong(4_492_800L + (500 - 208) * 432_000L));
  }

  @Test
  void epochOfIsTheInverseOnTestnet() {
    LongUnaryOperator epochOf = EpochSlots.epochOfNetwork("preview");
    assertEquals(0, epochOf.applyAsLong(0));
    assertEquals(0, epochOf.applyAsLong(86_400L - 1));
    assertEquals(1, epochOf.applyAsLong(86_400L));
    assertEquals(10, epochOf.applyAsLong(10 * 86_400L));
    // Unknown / null networks default to the testnet map (never throw).
    assertEquals(1, EpochSlots.epochOfNetwork(null).applyAsLong(86_400L));
    assertEquals(1, EpochSlots.epochOfNetwork("preprod").applyAsLong(86_400L));
  }

  /**
   * Regression: {@code epochOf} and {@code forNetwork} are exact inverses on both networks — {@code
   * epochOf(firstSlot(e)) == e} and {@code firstSlot(epochOf(s)) <= s < firstSlot(epochOf(s)+1)}.
   * Guards the mainnet Byron→Shelley boundary (a slot arithmetic class of bug).
   */
  @Test
  void epochOfAndFirstSlotRoundTrip() {
    for (String net : new String[] {"mainnet", "preview"}) {
      LongUnaryOperator firstSlot = EpochSlots.forNetwork(net);
      LongUnaryOperator epochOf = EpochSlots.epochOfNetwork(net);
      for (long e = 0; e < 600; e++) {
        long first = firstSlot.applyAsLong(e);
        assertEquals(e, epochOf.applyAsLong(first), net + " epochOf(firstSlot(" + e + "))");
        // Every slot in [first, next) maps back to e.
        long next = firstSlot.applyAsLong(e + 1);
        assertEquals(e, epochOf.applyAsLong(first), net + " start of epoch " + e);
        assertEquals(e, epochOf.applyAsLong(next - 1), net + " end of epoch " + e);
      }
    }
  }
}
