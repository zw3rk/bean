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
package com.zw3rk.bean.network.protocols.chainsync;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.Point;
import java.lang.foreign.MemorySegment;
import java.util.List;
import org.junit.jupiter.api.Test;

/** CN109: FindIntersect's non-empty points list is indefinite (9f..ff), empty is 0x80. */
final class Regression_w2in_cn109_findintersect_indefinite {

  private static final Point P = Point.at(7, new byte[32]);

  @Test
  void nonEmptyListIsIndefiniteAndRoundTrips() {
    // (+) and CN109 regression
    byte[] wire = ChainSync.findIntersect(List.of(P, Point.ORIGIN));
    assertEquals((byte) 0x82, wire[0]);
    assertEquals(0x04, wire[1]);
    assertEquals((byte) 0x9f, wire[2]);
    assertEquals((byte) 0xff, wire[wire.length - 1]);
    var decoded =
        (ChainSyncRequest.FindIntersect)
            ChainSync.decodeRequest(new CborReader(MemorySegment.ofArray(wire)));
    assertEquals(List.of(P, Point.ORIGIN), decoded.points());
  }

  @Test
  void emptyListIsDefiniteZero() {
    // (-) no indefinite framing for the empty list
    byte[] wire = ChainSync.findIntersect(List.of());
    assertEquals(3, wire.length);
    assertEquals((byte) 0x80, wire[2]);
  }
}
