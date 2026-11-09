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
package com.zw3rk.bean.network.protocols.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * ZD151: the per-slot hash set grew without bound, and slot-ordered eviction could flush a slot's
 * evidence inside the very {@code observe} call that recorded it (an old slot observed into a full
 * window was the oldest entry, so it was evicted at once).
 */
final class Regression_zd151_equivocation_guard_bounds_and_keeps_evidence {

  private static byte[] hash(int seed) {
    byte[] b = new byte[32];
    b[0] = (byte) seed;
    b[1] = (byte) (seed >>> 8);
    return b;
  }

  @Test
  void anOldSlotObservedIntoAFullWindowStillRecordsItsEquivocation() {
    LeiosEquivocationGuard guard = new LeiosEquivocationGuard(3);
    guard.observe(10, hash(1));
    guard.observe(11, hash(2));
    guard.observe(12, hash(3));
    assertFalse(guard.observe(1, hash(4)));
    assertTrue(guard.observe(1, hash(5)), "the second distinct EB for slot 1 is equivocation");
    assertTrue(guard.isEquivocated(1), "and the evidence must still be held afterwards");
    assertFalse(guard.shouldDiffuse(1, hash(6)));
    assertTrue(guard.retainedSlotCount() <= 3);
  }

  @Test
  void theWindowStillEvictsTheOldestOtherSlot() {
    LeiosEquivocationGuard guard = new LeiosEquivocationGuard(2);
    guard.observe(1, hash(1));
    guard.observe(2, hash(2));
    guard.observe(3, hash(3));
    assertEquals(2, guard.retainedSlotCount());
    assertEquals(0, guard.distinctEbCount(1));
    assertEquals(1, guard.distinctEbCount(3));
  }

  @Test
  void aSlotsHashSetIsBounded() {
    LeiosEquivocationGuard guard = new LeiosEquivocationGuard();
    for (int i = 0; i < 1000; i++) {
      guard.observe(7, hash(i));
    }
    assertEquals(LeiosEquivocationGuard.MAX_HASHES_PER_SLOT, guard.distinctEbCount(7));
    assertTrue(guard.isEquivocated(7));
  }
}
