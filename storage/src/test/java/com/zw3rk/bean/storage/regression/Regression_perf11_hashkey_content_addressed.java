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
package com.zw3rk.bean.storage.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.storage.HashKey;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (2026-07-13 deep review, PERF-11): the block/body indices were keyed by {@code
 * HexFormat.formatHex(hash)} — a fresh 64-char String allocated on every probe (several per adopted
 * block, two-to-four per served header/body per peer), one of the steadiest small-allocation
 * streams in the process. The fix keys them by {@link HashKey}, a content-addressed wrapper over
 * the raw bytes with a cached {@code Arrays.hashCode}.
 *
 * <p>These tests pin the two guarantees a map key must have: {@link HashKey#equals}/{@link
 * HashKey#hashCode} are <b>content-based</b> (equal content ⇒ equal key + equal hash, distinct
 * content ⇒ unequal), and the store's map lookups still <b>behave identically</b> to the old hex
 * keys (a lookup with a distinct-instance but equal-content hash hits the same entry).
 */
final class Regression_perf11_hashkey_content_addressed {

  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    h[31] = (byte) b;
    h[30] = (byte) (b >> 8);
    return h;
  }

  @Test
  void equalsAndHashCodeAreContentBasedNotIdentity() {
    byte[] a = hash(7);
    byte[] aCopy = hash(7); // equal content, distinct instance
    byte[] b = hash(8);

    HashKey ka = new HashKey(a);
    HashKey kaCopy = new HashKey(aCopy);
    HashKey kb = new HashKey(b);

    assertEquals(ka, kaCopy, "equal content ⇒ equal key");
    assertEquals(ka.hashCode(), kaCopy.hashCode(), "equal content ⇒ equal hashCode");
    assertNotEquals(ka, kb, "distinct content ⇒ unequal key");
    // hashCode is consistent with equals (cached value equals a fresh Arrays.hashCode).
    assertEquals(java.util.Arrays.hashCode(a), ka.hashCode(), "cached hashCode == Arrays.hashCode");
    assertEquals(HexFormat.of().formatHex(a), ka.toHex(), "toHex is the lowercase hex, for logs");
  }

  @Test
  void behavesIdenticallyToHexKeyInAMap() {
    Map<HashKey, String> map = new HashMap<>();
    map.put(new HashKey(hash(1)), "one");
    map.put(new HashKey(hash(2)), "two");

    // Look up with a distinct-instance, equal-content hash — must hit (content addressing).
    assertEquals("one", map.get(new HashKey(hash(1))));
    assertEquals("two", map.get(new HashKey(hash(2))));
    assertTrue(map.get(new HashKey(hash(3))) == null, "unknown hash ⇒ miss");
    // A re-put on an equal-content key replaces the entry (one logical key, no duplicate).
    map.put(new HashKey(hash(1)), "ONE");
    assertEquals(2, map.size(), "equal-content re-put replaced, not duplicated");
    assertEquals("ONE", map.get(new HashKey(hash(1))));
  }

  @Test
  void immutableDbLookupsAreContentAddressedAcrossDistinctArrays(@TempDir Path dir) {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("immutable"))) {
      db.append(0, 100, hash(0), new byte[] {1}, new byte[] {10, 11});
      db.append(1, 200, hash(1), new byte[] {2}, new byte[] {20, 21});

      // Query with fresh, distinct-instance hashes: the HashKey-backed index resolves by content.
      assertArrayEquals(new byte[] {20, 21}, db.get(hash(1)).orElseThrow().body());
      assertEquals(1, db.blockNo(hash(1)).orElseThrow());
      assertTrue(db.get(hash(9)).isEmpty(), "unknown hash ⇒ empty");
      assertArrayEquals(
          hash(1), db.findIntersect(java.util.List.of(hash(1), hash(9))).orElseThrow());
    }
  }
}
