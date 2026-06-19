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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

/** Positive + negative coverage for {@link IndexPoint} (rules 4/8). */
final class IndexPointTest {

  private static byte[] hash(int fill) {
    byte[] h = new byte[IndexPoint.HASH_LEN];
    Arrays.fill(h, (byte) fill);
    return h;
  }

  // ---- positive --------------------------------------------------------------------------------

  @Test
  void accessorsAndHex() {
    IndexPoint p = new IndexPoint(42L, hash(0xAB));
    assertEquals(42L, p.slot());
    assertArrayEquals(hash(0xAB), p.hash());
    assertEquals("ab".repeat(IndexPoint.HASH_LEN), p.hashHex());
    assertTrue(p.hasHash(hash(0xAB)));
    assertFalse(p.hasHash(hash(0x01)));
  }

  @Test
  void inputArrayIsDefensivelyCopied() {
    byte[] src = hash(0x01);
    IndexPoint p = new IndexPoint(1L, src);
    src[0] = 0x7F; // mutate the source after construction
    assertEquals(0x01, p.hash()[0], "stored hash must not alias the caller's array");
  }

  @Test
  void outputArrayIsDefensivelyCopied() {
    IndexPoint p = new IndexPoint(1L, hash(0x01));
    byte[] out = p.hash();
    out[0] = 0x7F; // mutate the returned array
    assertEquals(0x01, p.hash()[0], "accessor must return a fresh copy each call");
  }

  @Test
  void valueEqualityAndHashCode() {
    IndexPoint a = new IndexPoint(7L, hash(0x05));
    IndexPoint b = new IndexPoint(7L, hash(0x05));
    assertEquals(a, b, "equal by value, not array identity");
    assertEquals(a.hashCode(), b.hashCode());
    assertNotEquals(a, new IndexPoint(8L, hash(0x05)));
    assertNotEquals(a, new IndexPoint(7L, hash(0x06)));
  }

  @Test
  void chainOrderBySlotThenHash() {
    IndexPoint lowSlot = new IndexPoint(1L, hash(0xFF));
    IndexPoint highSlot = new IndexPoint(2L, hash(0x00));
    assertTrue(lowSlot.compareTo(highSlot) < 0, "slot dominates the order");

    IndexPoint sameSlotLowHash = new IndexPoint(5L, hash(0x01));
    IndexPoint sameSlotHighHash = new IndexPoint(5L, hash(0x02));
    assertTrue(sameSlotLowHash.compareTo(sameSlotHighHash) < 0, "hash breaks same-slot ties");
    assertEquals(0, sameSlotLowHash.compareTo(new IndexPoint(5L, hash(0x01))));
  }

  // ---- negative --------------------------------------------------------------------------------

  @Test
  void rejectsNullHash() {
    assertThrows(NullPointerException.class, () -> new IndexPoint(0L, null));
  }

  @Test
  void rejectsNegativeSlot() {
    assertThrows(IllegalArgumentException.class, () -> new IndexPoint(-1L, hash(0x00)));
  }

  @Test
  void rejectsWrongHashLength() {
    assertThrows(IllegalArgumentException.class, () -> new IndexPoint(0L, new byte[31]));
    assertThrows(IllegalArgumentException.class, () -> new IndexPoint(0L, new byte[33]));
    assertThrows(IllegalArgumentException.class, () -> new IndexPoint(0L, new byte[0]));
  }
}
