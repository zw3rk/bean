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

import org.junit.jupiter.api.Test;

/**
 * {@link Hash32} — the 32-byte (Blake2b-256 / HASH) content-identity wrapper. Same value-semantics
 * contract as {@link Hash28Test}, at the 32-byte length.
 */
final class Hash32Test {

  private static byte[] pattern(int len) {
    byte[] b = new byte[len];
    for (int i = 0; i < len; i++) {
      b[i] = (byte) (i * 11 + 3);
    }
    return b;
  }

  @Test
  void ofAcceptsExactly32Bytes() {
    byte[] raw = pattern(32);
    Hash32 h = Hash32.of(raw);
    assertEquals(32, h.length());
    assertArrayEquals(raw, h.toBytes());
  }

  @Test
  void equalContentEqualsAndHashes() {
    Hash32 a = Hash32.of(pattern(32));
    Hash32 b = Hash32.of(pattern(32));
    assertNotSame(a, b);
    assertEquals(a, b);
    assertEquals(a.hashCode(), b.hashCode());
  }

  @Test
  void differentContentNotEqual() {
    Hash32 a = Hash32.of(pattern(32));
    byte[] other = pattern(32);
    other[31] ^= 0xFF;
    assertFalse(a.equals(Hash32.of(other)));
  }

  @Test
  void mutatingSourceAfterConstructionDoesNotChangeIdentity() {
    byte[] raw = pattern(32);
    byte[] snapshot = raw.clone();
    Hash32 h = Hash32.of(raw);
    int cachedHash = h.hashCode();

    raw[10] ^= 0xFF;

    assertArrayEquals(snapshot, h.toBytes());
    assertEquals(cachedHash, h.hashCode());
  }

  @Test
  void toBytesReturnsAFreshCopyEachCall() {
    Hash32 h = Hash32.of(pattern(32));
    byte[] out1 = h.toBytes();
    byte[] out2 = h.toBytes();
    assertNotSame(out1, out2);
    out1[0] ^= 0xFF;
    assertArrayEquals(pattern(32), h.toBytes());
  }

  @Test
  void fromHexRoundTrips() {
    String hex = "0e5751c026e543b2e8ab2eb06099daa1d1e5df47778f7787faab45cdf12fe3a8";
    assertEquals(hex, Hash32.fromHex(hex).toHex());
  }

  @Test
  void rejectsTooShort() {
    assertThrows(IllegalArgumentException.class, () -> Hash32.of(new byte[31]));
  }

  @Test
  void rejectsTooLong() {
    assertThrows(IllegalArgumentException.class, () -> Hash32.of(new byte[33]));
  }

  @Test
  void rejectsNull() {
    assertThrows(NullPointerException.class, () -> Hash32.of(null));
  }
}
