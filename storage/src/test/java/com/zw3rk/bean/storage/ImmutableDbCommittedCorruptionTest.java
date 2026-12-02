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
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class ImmutableDbCommittedCorruptionTest {
  @Test
  void corruptCommittedHeaderNeverAuthorizesTruncation(@TempDir Path dir) throws Exception {
    for (int record : new int[] {0, 1}) {
      for (int length : new int[] {-1, Integer.MAX_VALUE, 4096}) {
        Path store = dir.resolve(record + "-" + length);
        seed(store);
        Path segment = store.resolve("seg-00000000.dat");
        byte[] corrupt = Files.readAllBytes(segment);
        // Each record: 20-byte identity, 32-byte hash, two lengths and one byte per payload.
        ByteBuffer.wrap(corrupt).putInt(record * 62 + 52, length);
        Files.write(segment, corrupt);
        byte[] sidecar = Files.readAllBytes(store.resolve("index"));
        assertThrows(StorageException.class, () -> new ImmutableDb(store));
        assertArrayEquals(corrupt, Files.readAllBytes(segment), "failed open preserves all evidence");
        assertArrayEquals(sidecar, Files.readAllBytes(store.resolve("index")));
      }
    }
  }

  @Test
  void duplicateHashSidecarFallbackStillProtectsCommittedBytes(@TempDir Path store) throws Exception {
    try (ImmutableDb db = new ImmutableDb(store)) {
      for (int n = 0; n < 2; n++) {
        db.append(n, n, new byte[32], new byte[] {1}, new byte[] {2});
      }
    }
    Path segment = store.resolve("seg-00000000.dat");
    byte[] corrupt = Files.readAllBytes(segment);
    ByteBuffer.wrap(corrupt).putInt(52, 4096);
    Files.write(segment, corrupt);
    assertThrows(StorageException.class, () -> new ImmutableDb(store));
    assertArrayEquals(corrupt, Files.readAllBytes(segment));
  }

  @Test
  void invalidFramingWithoutASidecarAlsoFailsClosed(@TempDir Path store) throws Exception {
    seed(store);
    Files.delete(store.resolve("index"));
    Path segment = store.resolve("seg-00000000.dat");
    byte[] corrupt = Files.readAllBytes(segment);
    ByteBuffer.wrap(corrupt).putInt(52, -1);
    Files.write(segment, corrupt);
    assertThrows(StorageException.class, () -> new ImmutableDb(store));
    assertArrayEquals(corrupt, Files.readAllBytes(segment));
  }

  @Test
  void incompleteAppendBeyondTheCommittedExtentStillHeals(@TempDir Path store) throws Exception {
    seed(store);
    Path segment = store.resolve("seg-00000000.dat");
    long committed = Files.size(segment);
    // A complete identity with no header/body: an interrupted append after the clean close.
    byte[] tail = ByteBuffer.allocate(52).putLong(3).putLong(3).putInt(32).put(new byte[32]).array();
    Files.write(segment, tail, StandardOpenOption.APPEND);
    try (ImmutableDb recovered = new ImmutableDb(store)) {
      assertEquals(3, recovered.size());
      assertEquals(committed, Files.size(segment));
    }
  }

  private static void seed(Path store) {
    try (ImmutableDb db = new ImmutableDb(store)) {
      for (int n = 0; n < 3; n++) {
        byte[] hash = new byte[32];
        hash[31] = (byte) n;
        db.append(n, n, hash, new byte[] {(byte) n}, new byte[] {(byte) n});
      }
    }
  }
}
