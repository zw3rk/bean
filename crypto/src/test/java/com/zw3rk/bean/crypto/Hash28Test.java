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
package com.zw3rk.bean.crypto;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * {@link Hash28} — the 28-byte (Blake2b-224 / ADDRHASH) content-identity wrapper. Covers length
 * validation, defensive copy-in AND copy-out, content equality/hashCode, and the caching contract.
 */
final class Hash28Test {

  private static byte[] pattern(int len) {
    byte[] b = new byte[len];
    for (int i = 0; i < len; i++) {
      b[i] = (byte) (i * 7 + 1);
    }
    return b;
  }

  // --- positive: construction, length, content access ---

  @Test
  void ofAcceptsExactly28Bytes() {
    byte[] raw = pattern(28);
    Hash28 h = Hash28.of(raw);
    assertEquals(28, h.length());
    assertArrayEquals(raw, h.toBytes());
  }

  @Test
  void fromHexRoundTrips() {
    Hash28 h = Hash28.fromHex("836cc68931c2e4e3e838602eca1902591d216837bafddfe6f0c8cb07");
    assertEquals("836cc68931c2e4e3e838602eca1902591d216837bafddfe6f0c8cb07", h.toHex());
  }

  // --- content equality across two byte-identical instances ---

  @Test
  void equalContentEqualsAndHashes() {
    Hash28 a = Hash28.of(pattern(28));
    Hash28 b = Hash28.of(pattern(28));
    assertNotSame(a, b);
    assertEquals(a, b);
    assertEquals(a.hashCode(), b.hashCode());
  }

  @Test
  void differentContentNotEqual() {
    Hash28 a = Hash28.of(pattern(28));
    byte[] other = pattern(28);
    other[0] ^= 0xFF;
    assertFalse(a.equals(Hash28.of(other)));
  }

  // --- defensive copy-IN: mutating the source array after construction must not change identity
  // ---

  @Test
  void mutatingSourceAfterConstructionDoesNotChangeIdentity() {
    byte[] raw = pattern(28);
    byte[] snapshot = raw.clone();
    Hash28 h = Hash28.of(raw);
    int cachedHash = h.hashCode();

    raw[0] ^= 0xFF; // mutate the caller's array AFTER handing it over

    assertArrayEquals(
        snapshot, h.toBytes(), "copy-in: stored bytes must be independent of the source");
    assertEquals(cachedHash, h.hashCode(), "cached hashCode must be stable");
    assertEquals(Hash28.of(snapshot), h);
  }

  // --- defensive copy-OUT: mutating a returned array must not change identity, and toBytes()
  // copies ---

  @Test
  void toBytesReturnsAFreshCopyEachCall() {
    Hash28 h = Hash28.of(pattern(28));
    byte[] out1 = h.toBytes();
    byte[] out2 = h.toBytes();
    assertNotSame(out1, out2, "each toBytes() must allocate a fresh copy");
    assertArrayEquals(out1, out2);

    out1[3] ^= 0xFF; // mutate a copy-out
    assertArrayEquals(
        pattern(28), h.toBytes(), "copy-out: mutating a returned array must not leak back");
  }

  @Test
  void copyIntoWritesTheContentWithoutExposingBacking() {
    Hash28 h = Hash28.of(pattern(28));
    byte[] dst = new byte[32];
    h.copyInto(dst, 4);
    assertArrayEquals(pattern(28), Arrays.copyOfRange(dst, 4, 32));
  }

  @Test
  void byteAtReadsIndividualBytes() {
    byte[] raw = pattern(28);
    Hash28 h = Hash28.of(raw);
    for (int i = 0; i < 28; i++) {
      assertEquals(raw[i], h.byteAt(i));
    }
  }

  // --- negative: length validation and null ---

  @Test
  void rejectsTooShort() {
    assertThrows(IllegalArgumentException.class, () -> Hash28.of(new byte[27]));
  }

  @Test
  void rejectsTooLong() {
    assertThrows(IllegalArgumentException.class, () -> Hash28.of(new byte[29]));
  }

  @Test
  void rejectsEmpty() {
    assertThrows(IllegalArgumentException.class, () -> Hash28.of(new byte[0]));
  }

  @Test
  void rejectsNull() {
    assertThrows(NullPointerException.class, () -> Hash28.of(null));
  }

  // --- map-key semantics: a Hash28 is a safe HashMap key ---

  @Test
  void usableAsMapKey() {
    java.util.Map<Hash28, String> m = new java.util.HashMap<>();
    m.put(Hash28.of(pattern(28)), "v");
    assertTrue(m.containsKey(Hash28.of(pattern(28))));
    assertEquals("v", m.get(Hash28.of(pattern(28))));
  }
}
