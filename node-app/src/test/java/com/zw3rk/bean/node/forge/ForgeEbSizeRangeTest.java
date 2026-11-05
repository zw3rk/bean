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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ForgeEbSizeRangeTest {

  @Test
  void unsetOrMalformedIsOff() {
    assertNull(ForgeEbSizeRange.parse(null, null));
    assertNull(ForgeEbSizeRange.parse("", null));
    assertNull(ForgeEbSizeRange.parse("abc", null));
    assertNull(ForgeEbSizeRange.parse("1000", null));
    assertNull(ForgeEbSizeRange.parse("0-10", null));
    assertNull(ForgeEbSizeRange.parse("2000-1000", null));
  }

  @Test
  void drawsStayWithinTheRangeAndVary() {
    ForgeEbSizeRange r = ForgeEbSizeRange.parse("1000000-2000000", "42");
    assertNotNull(r);
    long lo = Long.MAX_VALUE;
    long hi = 0;
    for (long slot = 0; slot < 2000; slot++) {
      long d = r.drawFor(slot);
      assertTrue(d >= 1_000_000L && d <= 2_000_000L, "draw " + d);
      lo = Math.min(lo, d);
      hi = Math.max(hi, d);
    }
    assertTrue(hi - lo > 800_000L, "uniform spread, got " + lo + ".." + hi);
    assertEquals(2000L, r.draws());
  }

  @Test
  void aSlotKeepsItsDrawAndTheSeedReproduces() {
    ForgeEbSizeRange a = ForgeEbSizeRange.parse("1000-5000", "9");
    ForgeEbSizeRange b = ForgeEbSizeRange.parse("1000-5000", "9");
    List<Long> seqA = new ArrayList<>();
    List<Long> seqB = new ArrayList<>();
    for (long slot = 1; slot <= 20; slot++) {
      long drawn = a.drawFor(slot);
      seqA.add(drawn);
      seqB.add(b.drawFor(slot));
      assertEquals(drawn, a.drawFor(slot), "re-forge reuses the draw");
    }
    assertEquals(seqA, seqB, "same seed, same sequence");
    assertEquals(20L, a.draws());
  }

  @Test
  void withoutLiveParamsTheFallbackProtocolLimitClamps() {
    ForgeEbSizeRange.setProtocolMaxSource(null);
    ForgeEbSizeRange r = ForgeEbSizeRange.parse("11000000-90000000", "1");
    for (long slot = 0; slot < 200; slot++) {
      assertTrue(r.drawFor(slot) <= ForgeEbSizeRange.PROTOCOL_MAX_BYTES);
    }
  }

  @Test
  void theLiveSizeEbTxClampsTheDraw() {
    try {
      ForgeEbSizeRange.setProtocolMaxSource(slot -> 2_000_000L);
      ForgeEbSizeRange above = ForgeEbSizeRange.parse("1500000-9000000", "3");
      ForgeEbSizeRange wholly = ForgeEbSizeRange.parse("5000000-9000000", "3");
      for (long slot = 0; slot < 300; slot++) {
        long d = above.drawFor(slot);
        assertTrue(d >= 1_500_000L && d <= 2_000_000L, "draw " + d);
        assertEquals(2_000_000L, wholly.drawFor(slot), "range wholly above sizeEbTx");
      }
      ForgeEbSizeRange.setProtocolMaxSource(slot -> 1_000_000L); // a later epoch lowers it
      assertEquals(1_000_000L, above.drawFor(1000L));
    } finally {
      ForgeEbSizeRange.setProtocolMaxSource(null);
    }
  }

  @Test
  void minCapTreatsZeroAsOff() {
    assertEquals(5, ForgeEbSizeRange.minCap(0, 5));
    assertEquals(5, ForgeEbSizeRange.minCap(5, 0));
    assertEquals(3, ForgeEbSizeRange.minCap(3, 5));
    assertEquals(0, ForgeEbSizeRange.minCap(0, 0));
  }

  @Test
  void appliedCapIsRecordedPerSlotAndMetricsRender() {
    ForgeEbSizeRange r = ForgeEbSizeRange.parse("100-100", "1");
    r.drawFor(5L);
    r.noteApplied(5L, 60L);
    assertEquals(60L, r.appliedAt(5L));
    assertEquals(0L, r.appliedAt(6L));
    assertTrue(r.prometheus().contains("bean_forge_eb_drawn_limit_bytes 100"));
  }
}
