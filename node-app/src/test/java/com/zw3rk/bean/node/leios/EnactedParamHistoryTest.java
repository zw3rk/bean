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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/** PARAM-RESTORE (phase 2): the immutable enacted-update history and its canonical encoding. */
final class EnactedParamHistoryTest {

  private static final byte[] U1 = {1, 2, 3};
  private static final byte[] U2 = {4, 5};

  private static EnactedParamHistory sample() {
    return EnactedParamHistory.EMPTY.plus(24, List.of(U1, U2)).plus(30, List.of(U2));
  }

  @Test
  void encodeDecodeRoundTripsAndIsCanonical() {
    EnactedParamHistory h = sample();
    EnactedParamHistory back = EnactedParamHistory.decode(h.encode());
    assertEquals(h, back);
    assertArrayEquals(h.encode(), back.encode());
    // built in the other order: the same value, the same bytes
    EnactedParamHistory other =
        EnactedParamHistory.EMPTY.plus(30, List.of(U2)).plus(24, List.of(U1, U2));
    assertEquals(h, other);
    assertArrayEquals(h.encode(), other.encode());
  }

  @Test
  void anEmptyHistoryRoundTripsAndAnEmptyListIsNeverStored() {
    assertEquals(
        EnactedParamHistory.EMPTY, EnactedParamHistory.decode(EnactedParamHistory.EMPTY.encode()));
    assertTrue(EnactedParamHistory.EMPTY.plus(5, List.of()).isEmpty());
    assertTrue(sample().plus(24, List.of()).entries().keySet().equals(java.util.Set.of(30L)));
  }

  @Test
  void upToKeepsOnlyEntriesAtOrBelowTheEpoch() {
    EnactedParamHistory h = sample();
    assertEquals(2, h.upTo(30).size());
    assertEquals(1, h.upTo(29).size());
    assertEquals(1, h.upTo(24).size());
    assertTrue(h.upTo(23).isEmpty());
    assertEquals(2, h.size(), "upTo does not change the original");
  }

  @Test
  void theValueIsImmutableAndCopiesItsBytes() {
    byte[] mine = {9, 9};
    Map<Long, List<byte[]>> in = new TreeMap<>();
    in.put(1L, List.of(mine));
    EnactedParamHistory h = EnactedParamHistory.of(in);
    mine[0] = 0;
    in.clear();
    assertArrayEquals(new byte[] {9, 9}, h.entries().get(1L).get(0));
    h.entries().get(1L).get(0)[0] = 0; // a copy: the history is unchanged
    assertArrayEquals(new byte[] {9, 9}, h.entries().get(1L).get(0));
    assertNotEquals(h, EnactedParamHistory.EMPTY);
  }

  @Test
  void decodeRefusesAnythingEncodeDoesNotWrite() {
    // descending epochs
    byte[] descending =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(30)
            .writeArrayHeader(1)
            .writeBytes(U1)
            .writeUInt(24)
            .writeArrayHeader(1)
            .writeBytes(U1)
            .toByteArray();
    assertThrows(IllegalArgumentException.class, () -> EnactedParamHistory.decode(descending));
    // an epoch with no updates
    byte[] emptyList =
        new CborWriter().writeMapHeader(1).writeUInt(24).writeArrayHeader(0).toByteArray();
    assertThrows(IllegalArgumentException.class, () -> EnactedParamHistory.decode(emptyList));
    // trailing bytes
    byte[] good = sample().encode();
    byte[] trailing = java.util.Arrays.copyOf(good, good.length + 1);
    assertThrows(IllegalArgumentException.class, () -> EnactedParamHistory.decode(trailing));
    // not a map at all
    assertThrows(IllegalArgumentException.class, () -> EnactedParamHistory.decode(new byte[] {1}));
    assertThrows(IllegalArgumentException.class, () -> EnactedParamHistory.decode(new byte[0]));
    // a negative epoch
    assertThrows(
        IllegalArgumentException.class, () -> EnactedParamHistory.of(Map.of(-1L, List.of(U1))));
  }
}
