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
package com.zw3rk.bean.testkit.ledgerrules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture.Bound;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture.Era;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture.EraHistory;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Slot to epoch, forecast horizon and the JSON reader, on hand-built values. */
class EraHistoryAndJsonTest {

  private static Era era(long startSlot, long startEpoch, Long endSlot, long size, String name) {
    Bound end =
        endSlot == null
            ? null
            : new Bound(endSlot, endSlot, startEpoch + (endSlot - startSlot) / size);
    return new Era(new Bound(startSlot, startSlot, startEpoch), end, size, 1000, name);
  }

  /** One open Conway era from slot 0 with 432000-slot epochs (the shape of the shared preset). */
  private static final EraHistory ONE =
      new EraHistory(129600, List.of(era(0, 0, null, 432000, "Conway")));

  @Test
  void epochOfSlotInASingleEra() {
    assertEquals(0, ONE.epochOfSlot(0));
    assertEquals(0, ONE.epochOfSlot(431999));
    assertEquals(1, ONE.epochOfSlot(432000));
    assertEquals(3, ONE.epochOfSlot(3 * 432000 + 5));
  }

  @Test
  void horizonIsTheFirstSlotOfTheNextEpoch() {
    assertEquals(432000, ONE.horizonEndSlot(0));
    assertEquals(432000, ONE.horizonEndSlot(100));
    assertEquals(432000, ONE.horizonEndSlot(431999));
    assertEquals(864000, ONE.horizonEndSlot(432000));
  }

  @Test
  void anEraNotStartingAtZeroOffsetsSlotAndEpoch() {
    EraHistory h = new EraHistory(1, List.of(era(86400, 4, null, 432000, "Conway")));
    assertEquals(4, h.epochOfSlot(86400));
    assertEquals(4, h.epochOfSlot(86400 + 431999));
    assertEquals(5, h.epochOfSlot(86400 + 432000));
    assertEquals(86400 + 432000, h.horizonEndSlot(86400 + 7));
    assertThrows(IllegalArgumentException.class, () -> h.epochOfSlot(86399));
  }

  @Test
  void slotsAreAssignedToTheirEra() {
    EraHistory h =
        new EraHistory(
            1, List.of(era(0, 0, 100L, 10, "Babbage"), era(100, 10, null, 20, "Conway")));
    assertEquals(9, h.epochOfSlot(99));
    assertEquals(10, h.epochOfSlot(100));
    assertEquals(11, h.epochOfSlot(120));
    assertEquals(100, h.horizonEndSlot(95));
    assertEquals(120, h.horizonEndSlot(100));
  }

  @Test
  void aHorizonCrossingTheEndOfAnEraIsRefused() {
    EraHistory h =
        new EraHistory(1, List.of(era(0, 0, 95L, 10, "Babbage"), era(95, 9, null, 20, "Conway")));
    assertThrows(IllegalArgumentException.class, () -> h.horizonEndSlot(92));
  }

  // ---- Json ----

  @Test
  void jsonScalars() {
    Object o =
        Json.parse("{\"a\":[1,-2,18446744073709551616,1.5,\"x\\u0041\\n\",true,false,null]}");
    List<?> l = (List<?>) ((Map<?, ?>) o).get("a");
    assertEquals(1L, l.get(0));
    assertEquals(-2L, l.get(1));
    assertEquals(new BigInteger("18446744073709551616"), l.get(2));
    assertInstanceOf(java.math.BigDecimal.class, l.get(3));
    assertEquals("xA\n", l.get(4));
    assertEquals(Boolean.TRUE, l.get(5));
    assertEquals(Boolean.FALSE, l.get(6));
    assertNull(l.get(7));
  }

  @Test
  void jsonRejectsMalformedDocuments() {
    for (String bad :
        new String[] {
          "",
          "{",
          "[1,]x",
          "{\"a\":1,\"a\":2}",
          "{\"a\" 1}",
          "\"abc",
          "{} x",
          "[1 2]",
          "\"\\q\"",
          "-",
          "\"\\u12"
        }) {
      assertThrows(IllegalArgumentException.class, () -> Json.parse(bad), bad);
    }
  }

  @Test
  void quoteEscapes() {
    assertEquals("\"a\\\"b\\\\c\\n\\u0001\"", Json.quote("a\"b\\c\n\u0001"));
    assertEquals("a\"b", ((String) Json.parse(Json.quote("a\"b"))));
  }
}
