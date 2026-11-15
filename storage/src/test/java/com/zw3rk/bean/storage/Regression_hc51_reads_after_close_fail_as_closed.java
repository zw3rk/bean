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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * HC51: closing an {@link ImmutableDb} retires every segment, and a retired segment's read returns
 * {@code null}, which the store reported as an absent block. So after close a settled block that is
 * on disk read as "not found" while the in-memory tip was still served — a half-open view. Upstream
 * throws {@code ClosedDBError} on any read of a closed DB (ImmutableDB/Impl/State.hs at
 * ouroboros-consensus 0ce94ef21), and its rethrow policy shuts the node down for it.
 */
final class Regression_hc51_reads_after_close_fail_as_closed {

  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    h[31] = (byte) b;
    return h;
  }

  @Test
  void everyBlockReadOnAClosedStoreThrowsInsteadOfAnsweringAbsent(@TempDir Path dir) {
    ImmutableDb db = new ImmutableDb(dir.resolve("immutable"));
    db.append(0, 10, hash(0), new byte[] {1}, new byte[] {2, 3});
    db.append(1, 20, hash(1), new byte[] {4}, new byte[] {5, 6});
    // Control: open, both blocks read.
    assertArrayEquals(new byte[] {5, 6}, db.get(hash(1)).orElseThrow().body());
    db.close();

    assertThrows(StorageException.class, () -> db.get(hash(1)), "get");
    assertThrows(StorageException.class, () -> db.atNumber(0), "atNumber");
    assertThrows(StorageException.class, () -> db.atNumberHeader(0), "atNumberHeader");
    assertThrows(StorageException.class, () -> db.next(null), "next from the origin");
    assertThrows(StorageException.class, () -> db.next(hash(0)), "next");
    assertThrows(StorageException.class, () -> db.nextHeader(null), "nextHeader");
    assertThrows(StorageException.class, () -> db.get(hash(9)), "even an unknown hash");

    // The reopened store serves the blocks: nothing was lost, the closed handle just refuses.
    try (ImmutableDb reopened = new ImmutableDb(dir.resolve("immutable"))) {
      assertTrue(reopened.get(hash(1)).isPresent());
    }
  }
}
