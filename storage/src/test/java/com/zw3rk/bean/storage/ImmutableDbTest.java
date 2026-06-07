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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The append-only settled-chain store: blocks are appended in chain order and indexed by their
 * header hash, so the relay can find an intersection point, stream forward from any point, and
 * report its tip.
 */
final class ImmutableDbTest {

  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    h[31] = (byte) b;
    return h;
  }

  private static byte[] body(int b) {
    return new byte[] {(byte) b, (byte) (b + 1), (byte) (b + 2)};
  }

  private static byte[] header(int b) {
    return new byte[] {(byte) (b + 100)};
  }

  @Test
  void appendsAndReadsBackByHash(@TempDir Path dir) {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("immutable"))) {
      db.append(0, 100, hash(0), header(0), body(0));
      db.append(1, 200, hash(1), header(1), body(1));

      Optional<ImmutableDb.StoredBlock> got = db.get(hash(1));
      assertTrue(got.isPresent());
      assertEquals(1, got.get().blockNo());
      assertEquals(200, got.get().slotNo());
      assertArrayEquals(body(1), got.get().body());
      assertEquals(2, db.size());
    }
  }

  @Test
  void reportsTipAndOriginWhenEmpty(@TempDir Path dir) {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("immutable"))) {
      assertTrue(db.tip().isEmpty(), "an empty store has no tip");
      db.append(0, 100, hash(0), header(0), body(0));
      db.append(1, 200, hash(1), header(1), body(1));
      ImmutableDb.StoredBlock tip = db.tip().orElseThrow();
      assertEquals(1, tip.blockNo());
      assertArrayEquals(hash(1), tip.hash());
    }
  }

  @Test
  void streamsForwardFromAPoint(@TempDir Path dir) {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("immutable"))) {
      for (int i = 0; i < 4; i++) {
        db.append(i, 100L * i, hash(i), header(i), body(i));
      }
      // next(origin) is the first block; next(h) is the block right after h.
      assertEquals(0, db.next(null).orElseThrow().blockNo());
      assertEquals(2, db.next(hash(1)).orElseThrow().blockNo());
      assertTrue(db.next(hash(3)).isEmpty(), "nothing after the tip");
    }
  }

  @Test
  void findsTheBestIntersection(@TempDir Path dir) {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("immutable"))) {
      for (int i = 0; i < 4; i++) {
        db.append(i, 100L * i, hash(i), header(i), body(i));
      }
      // Among candidate hashes, the latest one on our chain wins.
      Optional<byte[]> found = db.findIntersect(List.of(hash(99), hash(2), hash(1)));
      assertArrayEquals(hash(2), found.orElseThrow());
      assertTrue(db.findIntersect(List.of(hash(98), hash(99))).isEmpty(), "no shared point");
    }
  }

  @Test
  void rejectsOutOfOrderBlockNumbers(@TempDir Path dir) {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("immutable"))) {
      db.append(0, 100, hash(0), header(0), body(0));
      // blockNo must increase by one; a gap or repeat is a programming error.
      assertThrows(StorageException.class, () -> db.append(2, 300, hash(2), header(2), body(2)));
      assertThrows(StorageException.class, () -> db.append(0, 100, hash(0), header(0), body(0)));
    }
  }

  @Test
  void survivesReopen(@TempDir Path dir) {
    Path file = dir.resolve("immutable");
    try (ImmutableDb db = new ImmutableDb(file)) {
      db.append(0, 100, hash(0), header(0), body(0));
      db.append(1, 200, hash(1), header(1), body(1));
    }
    try (ImmutableDb db = new ImmutableDb(file)) {
      assertEquals(2, db.size());
      assertEquals(1, db.tip().orElseThrow().blockNo());
      assertArrayEquals(body(1), db.get(hash(1)).orElseThrow().body());
      // appending continues the chain after the persisted tip
      db.append(2, 300, hash(2), header(2), body(2));
      assertEquals(3, db.size());
    }
  }

  @Test
  void ignoresATruncatedTailRecord(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("immutable");
    try (ImmutableDb db = new ImmutableDb(file)) {
      db.append(0, 100, hash(0), header(0), body(0));
      db.append(1, 200, hash(1), header(1), body(1));
    }
    // Simulate a crash mid-append: chop the file mid-way through the last record.
    long full = java.nio.file.Files.size(file);
    try (var ch =
        java.nio.channels.FileChannel.open(file, java.nio.file.StandardOpenOption.WRITE)) {
      ch.truncate(full - 2);
    }
    try (ImmutableDb db = new ImmutableDb(file)) {
      assertEquals(1, db.size(), "the half-written tail record is dropped");
      assertEquals(0, db.tip().orElseThrow().blockNo());
      assertFalse(db.get(hash(1)).isPresent());
    }
  }
}
