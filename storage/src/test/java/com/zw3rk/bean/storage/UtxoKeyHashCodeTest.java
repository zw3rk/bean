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
package com.zw3rk.bean.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** {@link UtxoKey#hashCode()} reads a fixed-size prefix; lookups and contracts must be unaffected. */
class UtxoKeyHashCodeTest {

  private static byte[] id(int fill) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) fill);
    return a;
  }

  @Test
  void equalKeysHashEqualAndDistinctKeysLookUpDistinctly() {
    UtxoKey a = new UtxoKey(id(7), 3);
    UtxoKey b = new UtxoKey(id(7), 3);
    assertEquals(a, b);
    assertEquals(a.hashCode(), b.hashCode());

    byte[] lastByte = id(7);
    lastByte[31] = 9;
    UtxoKey diffIx = new UtxoKey(id(7), 4);
    UtxoKey diffByte31 = new UtxoKey(lastByte, 3);
    assertNotEquals(a, diffIx);
    assertNotEquals(a, diffByte31);

    Map<UtxoKey, String> map = new HashMap<>();
    map.put(a, "a");
    map.put(diffIx, "ix");
    map.put(diffByte31, "b31");
    for (Map<UtxoKey, String> m : List.of(map, Map.copyOf(map))) {
      assertEquals("a", m.get(new UtxoKey(id(7), 3)));
      assertEquals("ix", m.get(new UtxoKey(id(7), 4)));
      assertEquals("b31", m.get(new UtxoKey(lastByte.clone(), 3)));
      assertNull(m.get(new UtxoKey(id(7), 5)));
    }
  }

  @Test
  void keysSharingTheFirstEightBytesStillResolveExactly() {
    Map<UtxoKey, Integer> map = new HashMap<>();
    for (int i = 0; i < 64; i++) {
      byte[] t = id(0x11); // identical first 8 bytes for every key
      t[31] = (byte) i;
      t[20] = (byte) (i * 3);
      map.put(new UtxoKey(t, 0), i);
    }
    assertEquals(64, map.size());
    Map<UtxoKey, Integer> copy = Map.copyOf(map);
    for (int i = 0; i < 64; i++) {
      byte[] t = id(0x11);
      t[31] = (byte) i;
      t[20] = (byte) (i * 3);
      UtxoKey k = new UtxoKey(t, 0);
      assertEquals(i, map.get(k));
      assertEquals(i, copy.get(k));
    }
    // Same prefix gives the same prefix-derived hash part, so hashes may collide, but equals must not.
    byte[] x = id(0x11);
    byte[] y = id(0x11);
    y[31] = 1;
    assertNotEquals(new UtxoKey(x, 0), new UtxoKey(y, 0));
  }

  @Test
  void equalsAndCompareToContractsAreUnchanged() {
    UtxoKey lo = new UtxoKey(id(1), 5);
    UtxoKey sameTxHigherIx = new UtxoKey(id(1), 6);
    UtxoKey higherTx = new UtxoKey(id(2), 0);
    byte[] hi = id(1);
    hi[31] = (byte) 0xFF; // unsigned compare: 0xFF sorts above 0x01
    UtxoKey highByte31 = new UtxoKey(hi, 0);

    assertTrue(lo.compareTo(sameTxHigherIx) < 0);
    assertTrue(sameTxHigherIx.compareTo(higherTx) < 0);
    assertTrue(sameTxHigherIx.compareTo(highByte31) < 0);
    assertEquals(0, lo.compareTo(new UtxoKey(id(1), 5)));
    assertEquals(lo, new UtxoKey(id(1), 5));
    assertNotEquals(lo, null);
    assertNotEquals(lo, "x");
    assertEquals(lo, lo);
  }
}
