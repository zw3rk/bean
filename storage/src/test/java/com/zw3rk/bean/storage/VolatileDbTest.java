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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Append-only persistence and index rebuild for {@link VolatileDb}. */
final class VolatileDbTest {

  private static byte[] block(int n, int fill) {
    byte[] b = new byte[n];
    Arrays.fill(b, (byte) fill);
    return b;
  }

  @Test
  void storesAndReadsBack(@TempDir Path dir) {
    Path file = dir.resolve("volatile.dat");
    byte[] b10 = block(100, 0xAA);
    byte[] b11 = block(250, 0xBB);
    try (VolatileDb db = new VolatileDb(file)) {
      db.put(10, b10);
      db.put(11, b11);
      assertEquals(2, db.size());
      assertArrayEquals(b10, db.get(10).orElseThrow());
      assertArrayEquals(b11, db.get(11).orElseThrow());
      assertTrue(db.get(12).isEmpty());
    }
  }

  @Test
  void skipsDuplicateBlockNumbers(@TempDir Path dir) {
    Path file = dir.resolve("volatile.dat");
    byte[] b = block(128, 0x5A);
    try (VolatileDb db = new VolatileDb(file)) {
      assertTrue(db.put(7, b), "first put writes");
      assertFalse(db.put(7, b), "a duplicate blockNo is skipped — no second on-disk record (M-10)");
      assertEquals(1, db.size());
    }
    try (VolatileDb reopened = new VolatileDb(file)) {
      assertEquals(1, reopened.size());
      assertArrayEquals(b, reopened.get(7).orElseThrow());
    }
  }

  @Test
  void survivesReopen(@TempDir Path dir) {
    Path file = dir.resolve("volatile.dat");
    byte[] b42 = block(512, 0xCD);
    try (VolatileDb db = new VolatileDb(file)) {
      db.put(42, b42);
    }
    // Reopen: the index must be rebuilt by scanning the file.
    try (VolatileDb reopened = new VolatileDb(file)) {
      assertEquals(1, reopened.size());
      assertArrayEquals(b42, reopened.get(42).orElseThrow());
    }
  }
}
