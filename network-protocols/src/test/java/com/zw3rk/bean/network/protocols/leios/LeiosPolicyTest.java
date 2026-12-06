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

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Tests for the freeze-independent Leios networking policy/state helpers: the freshest-first fetch
 * policy (M8.5), the equivocation guard (M8.1/M8.5), and the reuse set (M8.2).
 */
final class LeiosPolicyTest {

  private static byte[] h(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed + i);
    }
    return b;
  }

  // ---- FreshestFirstFetchPolicy ---------------------------------------------

  /** CN38: slots are unsigned words, so 2^63 and above are FRESHER than any small slot. */
  @Test
  void freshestFirstOrdersSlotsAbove2Pow63AsUnsigned() {
    List<FreshestFirstFetchPolicy.Offer> offers =
        List.of(
            new FreshestFirstFetchPolicy.Offer(100, h(1), 1),
            new FreshestFirstFetchPolicy.Offer(Long.MIN_VALUE, h(2), 1), // 2^63
            new FreshestFirstFetchPolicy.Offer(-1L, h(3), 1)); // 2^64-1
    assertEquals(-1L, FreshestFirstFetchPolicy.pickFreshest(offers).orElseThrow().slot());
    // (+) ordinary slots keep their order
    assertEquals(
        200,
        FreshestFirstFetchPolicy.pickFreshest(
                List.of(
                    new FreshestFirstFetchPolicy.Offer(100, h(1), 1),
                    new FreshestFirstFetchPolicy.Offer(200, h(2), 1)))
            .orElseThrow()
            .slot());
  }

  @Test
  void freshestFirstPicksHighestSlot() {
    var offers =
        List.of(
            new FreshestFirstFetchPolicy.Offer(100, h(1), 10),
            new FreshestFirstFetchPolicy.Offer(200, h(2), 20),
            new FreshestFirstFetchPolicy.Offer(150, h(3), 30));
    assertEquals(200, FreshestFirstFetchPolicy.pickFreshest(offers).orElseThrow().slot());
    assertTrue(FreshestFirstFetchPolicy.pickFreshest(List.of()).isEmpty());
  }

  @Test
  void freshestFirstAvoidsAProtocolStorm() {
    // A burst of 4 offers within 5 slots of the top (110), plus one pre-storm offer at 90.
    var offers =
        List.of(
            new FreshestFirstFetchPolicy.Offer(90, h(9), 5),
            new FreshestFirstFetchPolicy.Offer(107, h(1), 5),
            new FreshestFirstFetchPolicy.Offer(108, h(2), 5),
            new FreshestFirstFetchPolicy.Offer(109, h(3), 5),
            new FreshestFirstFetchPolicy.Offer(110, h(4), 5));
    // Plain freshest-first would take slot 110; storm-aware prefers the last pre-storm EB (90).
    assertEquals(110, FreshestFirstFetchPolicy.pickFreshest(offers).orElseThrow().slot());
    assertEquals(
        90, FreshestFirstFetchPolicy.pickFreshestAvoidingStorm(offers, 5, 4).orElseThrow().slot());
  }

  @Test
  void noStormFallsBackToFreshest() {
    var offers =
        List.of(
            new FreshestFirstFetchPolicy.Offer(100, h(1), 5),
            new FreshestFirstFetchPolicy.Offer(200, h(2), 5));
    assertEquals(
        200, FreshestFirstFetchPolicy.pickFreshestAvoidingStorm(offers, 5, 4).orElseThrow().slot());
  }

  // ---- LeiosEquivocationGuard -----------------------------------------------

  @Test
  void equivocationGuardFlagsAndStopsDiffusion() {
    LeiosEquivocationGuard g = new LeiosEquivocationGuard();
    assertFalse(g.observe(5, h(1))); // first EB for slot 5 — fine
    assertFalse(g.isEquivocated(5));
    assertTrue(g.shouldDiffuse(5, h(1))); // same hash again, still one distinct

    assertTrue(g.observe(5, h(2))); // a second, different EB for slot 5 → equivocation
    assertTrue(g.isEquivocated(5));
    assertEquals(2, g.distinctEbCount(5));
    assertFalse(g.shouldDiffuse(5, h(3))); // refuse to diffuse further EBs for the equivocated slot
  }

  @Test
  void equivocationGuardIsPerSlot() {
    LeiosEquivocationGuard g = new LeiosEquivocationGuard();
    g.observe(5, h(1));
    g.observe(5, h(2));
    assertTrue(g.isEquivocated(5));
    assertFalse(g.isEquivocated(6)); // a different slot is unaffected
    assertTrue(g.shouldDiffuse(6, h(1)));
  }

  // ---- LeiosSeenTxSet -------------------------------------------------------

  @Test
  void seenTxSetTracksAndDeduplicates() {
    LeiosSeenTxSet s = new LeiosSeenTxSet();
    assertTrue(s.markSeen(1, h(1)));
    assertFalse(s.markSeen(1, h(1))); // already present
    assertTrue(s.seen(h(1)));
    assertFalse(s.seen(h(2)));
    assertEquals(1, s.size());
  }

  @Test
  void seenTxSetAbsorbsAnEntireEb() {
    LeiosSeenTxSet s = new LeiosSeenTxSet();
    EndorserBlock eb =
        new EndorserBlock(
            List.of(new EndorserBlock.TxRef(h(1), 10), new EndorserBlock.TxRef(h(2), 20)));
    s.markAllSeen(1, eb);
    assertEquals(2, s.size());
    assertTrue(s.seen(h(1)));
    assertTrue(s.seen(h(2)));
  }
}
