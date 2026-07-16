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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * The shared {@link ContentBytes} base contract exercised across the concrete content-identity
 * types. The load-bearing property is <b>type-exact equality</b>: two distinct identity types that
 * happen to carry the same 32 bytes ({@link Hash32}, {@link TxId}, {@link BlockId}) must NOT
 * compare equal, so a {@link BlockId} can never be silently used where a {@link TxId} is expected
 * in a map.
 */
final class ContentBytesTest {

  private static byte[] bytes32() {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (i + 1);
    }
    return b;
  }

  @Test
  void distinctIdentityTypesWithIdenticalBytesAreNotEqual() {
    byte[] raw = bytes32();
    Hash32 h = Hash32.of(raw);
    TxId t = TxId.ofHash(raw);
    BlockId b = BlockId.ofHash(raw);

    // Byte content is identical...
    assertEquals(h.toHex(), t.toHex());
    assertEquals(t.toHex(), b.toHex());

    // ...but the types are distinct, so they must not be equal (type safety).
    assertNotEquals(h, t);
    assertNotEquals(t, b);
    assertNotEquals(h, b);
  }

  @Test
  void sameTypeSameBytesAreEqual() {
    byte[] raw = bytes32();
    assertEquals(TxId.ofHash(raw), TxId.ofHash(raw));
    assertEquals(BlockId.ofHash(raw), BlockId.ofHash(raw));
    assertEquals(TxId.ofHash(raw).hashCode(), TxId.ofHash(raw).hashCode());
  }

  @Test
  void notEqualToNullOrOtherObject() {
    Hash32 h = Hash32.of(bytes32());
    assertFalse(h.equals(null));
    assertFalse(h.equals("not a hash"));
  }

  @Test
  void toStringIsTypeTaggedHex() {
    Hash32 h = Hash32.of(bytes32());
    assertTrue(h.toString().startsWith("Hash32("), () -> "was: " + h);
    assertTrue(h.toString().contains(h.toHex()));
  }
}
