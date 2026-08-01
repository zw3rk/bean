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
package com.zw3rk.bean.sentry.validator;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

final class LedgerStatePointTest {

  @Test
  void ownsHashBytesAndComparesByValue() {
    byte[] hash = filled(0x31);
    LedgerStatePoint point = new LedgerStatePoint(42, hash);
    LedgerStatePoint equal = new LedgerStatePoint(42, filled(0x31));

    hash[0] = 0;
    assertArrayEquals(filled(0x31), point.hash());
    point.hash()[0] = 0;
    assertArrayEquals(filled(0x31), point.hash());
    assertEquals(equal, point);
    assertEquals(equal.hashCode(), point.hashCode());
    assertNotEquals(new LedgerStatePoint(43, filled(0x31)), point);
  }

  @Test
  void rejectsMalformedPoints() {
    assertThrows(IllegalArgumentException.class, () -> new LedgerStatePoint(-1, filled(0x31)));
    assertThrows(IllegalArgumentException.class, () -> new LedgerStatePoint(0, new byte[31]));
    assertThrows(NullPointerException.class, () -> new LedgerStatePoint(0, null));
  }

  private static byte[] filled(int value) {
    byte[] bytes = new byte[32];
    java.util.Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
