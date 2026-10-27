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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * T143: the guard recorded every announced {@code (slot, ebHash)} pair with no retention window, so
 * the map grew for the node's whole life. It now evicts the oldest slots past a bounded cap while
 * equivocation detection inside the window is unchanged.
 */
final class LeiosEquivocationGuardBoundTest {

  private static byte[] h(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed + i);
    }
    return b;
  }

  @Test
  void retentionIsBoundedAndEvictsOldestFirst() {
    LeiosEquivocationGuard g = new LeiosEquivocationGuard(4);
    for (long slot = 0; slot < 10; slot++) {
      g.observe(slot, h((int) slot));
    }
    assertEquals(4, g.retainedSlotCount(), "retention never exceeds the cap");
    // The four most recent slots survive; older ones age out of every answer.
    for (long slot = 0; slot < 6; slot++) {
      assertEquals(0, g.distinctEbCount(slot), "slot " + slot + " was evicted");
      assertFalse(g.isEquivocated(slot), "slot " + slot + " was evicted");
    }
    for (long slot = 6; slot < 10; slot++) {
      assertEquals(1, g.distinctEbCount(slot), "slot " + slot + " is retained");
    }
    // Re-observing an evicted slot starts it over (it no longer counts as seen).
    assertFalse(g.observe(0, h(100)), "an evicted slot is unknown again, not equivocated");
    assertEquals(4, g.retainedSlotCount(), "re-observing still respects the cap");
  }

  @Test
  void equivocationDetectionSurvivesWithinTheWindow() {
    LeiosEquivocationGuard g = new LeiosEquivocationGuard(4);
    assertFalse(g.observe(7, h(1)));
    for (long slot = 100; slot < 103; slot++) {
      g.observe(slot, h((int) slot));
    }
    assertTrue(g.observe(7, h(2)), "a second distinct EB still flags equivocation in-window");
    assertTrue(g.isEquivocated(7));
    assertFalse(g.shouldDiffuse(7, h(3)), "diffusion is still refused for the equivocated slot");
  }

  @Test
  void defaultCapMatchesTheDocumentedBound() {
    assertEquals(4096, LeiosEquivocationGuard.MAX_RETAINED_SLOTS);
    LeiosEquivocationGuard g = new LeiosEquivocationGuard();
    for (long slot = 0; slot < LeiosEquivocationGuard.MAX_RETAINED_SLOTS + 100; slot++) {
      g.observe(slot, h((int) slot));
    }
    assertEquals(
        LeiosEquivocationGuard.MAX_RETAINED_SLOTS,
        g.retainedSlotCount(),
        "the default guard stays bounded past the cap");
  }

  @Test
  void nonPositiveCapIsRejected() {
    assertThrows(IllegalArgumentException.class, () -> new LeiosEquivocationGuard(0));
    assertThrows(IllegalArgumentException.class, () -> new LeiosEquivocationGuard(-1));
  }
}
