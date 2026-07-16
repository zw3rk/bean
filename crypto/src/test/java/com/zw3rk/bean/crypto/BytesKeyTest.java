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
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@link BytesKey} — the any-length content-identity wrapper, the general-purpose safe dedup/map
 * key (the E2 fix for {@code byte[]}-keyed maps using reference equality). Any length is accepted;
 * the value-semantics contract (copy-in, copy-out, content equality, cached hash) is identical to
 * the fixed-length hashes.
 */
final class BytesKeyTest {

  private static byte[] bytes(int... values) {
    byte[] b = new byte[values.length];
    for (int i = 0; i < values.length; i++) {
      b[i] = (byte) values[i];
    }
    return b;
  }

  @Test
  void acceptsArbitraryLengths() {
    assertEquals(0, BytesKey.of(new byte[0]).length());
    assertEquals(1, BytesKey.of(bytes(0xAB)).length());
    assertEquals(100, BytesKey.of(new byte[100]).length());
  }

  @Test
  void equalContentEqualsAndHashes() {
    BytesKey a = BytesKey.of(bytes(1, 2, 3, 4, 5));
    BytesKey b = BytesKey.of(bytes(1, 2, 3, 4, 5));
    assertNotSame(a, b);
    assertEquals(a, b);
    assertEquals(a.hashCode(), b.hashCode());
  }

  @Test
  void differentLengthNotEqual() {
    assertTrue(!BytesKey.of(bytes(1, 2, 3)).equals(BytesKey.of(bytes(1, 2, 3, 4))));
  }

  @Test
  void mutatingSourceAfterConstructionDoesNotChangeIdentity() {
    byte[] raw = bytes(9, 8, 7, 6);
    byte[] snapshot = raw.clone();
    BytesKey k = BytesKey.of(raw);
    int cachedHash = k.hashCode();

    raw[0] = 0;
    raw[3] = 0;

    assertArrayEquals(snapshot, k.toBytes());
    assertEquals(cachedHash, k.hashCode());
  }

  @Test
  void toBytesReturnsAFreshCopy() {
    BytesKey k = BytesKey.of(bytes(4, 5, 6));
    byte[] out = k.toBytes();
    assertNotSame(out, k.toBytes());
    out[0] = 0;
    assertArrayEquals(bytes(4, 5, 6), k.toBytes());
  }

  @Test
  void fromHexRoundTrips() {
    assertEquals("deadbeef", BytesKey.fromHex("deadbeef").toHex());
  }

  @Test
  void rejectsNull() {
    assertThrows(NullPointerException.class, () -> BytesKey.of(null));
  }

  @Test
  void usableAsMapKeyWhereRawArrayWouldFail() {
    Map<BytesKey, Integer> m = new HashMap<>();
    m.put(BytesKey.of(bytes(0x00, 0x11, 0x22)), 42);
    // A distinct, byte-identical array resolves to the same value — the whole point vs a raw byte[]
    // key (which would use reference equality and miss).
    assertEquals(42, m.get(BytesKey.of(bytes(0x00, 0x11, 0x22))));
  }
}
