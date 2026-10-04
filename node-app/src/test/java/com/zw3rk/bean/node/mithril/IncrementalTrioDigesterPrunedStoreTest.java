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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.SealPolicy;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * An empty result from {@link IncrementalTrioDigester#collectChunkBlocks} must never be read as
 * "an empty chunk" unless the store positively holds the range around it. A store being pruned
 * concurrently (HistoryRetention's Pruner thread) can look empty or start past the chunk; caching
 * the empty-file trio then would commit a wrong digest with a valid CRC on a node that cannot
 * rebuild it (plan section 8 item 4: fail closed).
 */
final class IncrementalTrioDigesterPrunedStoreTest {

  private static final ImmutableChunkInfo TINY = new ImmutableChunkInfo(10, true);
  private static final long[] SLOTS = {0, 5, 10, 15, 20, 25, 30};

  private static ImmutableDb store(Path dir) {
    // one segment per 10-slot chunk, so pruneBelow can drop whole chunks
    ImmutableDb db = new ImmutableDb(dir, new SealPolicy(Long.MAX_VALUE, 10, 0));
    for (int i = 0; i < SLOTS.length; i++) {
      byte[] h = new byte[32];
      Arrays.fill(h, (byte) (0x40 + i));
      db.append(
          i,
          SLOTS[i],
          h,
          new byte[] {0},
          new byte[] {(byte) 0x82, 0x06, (byte) 0x82, 0x43, (byte) i, 1, 2, 0x40},
          false);
    }
    db.sync();
    return db;
  }

  @Test
  void anEmptyStoreIsRefusedNotAnEmptyChunk(@TempDir Path dir) {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("db"))) {
      assertThrows(
          IllegalStateException.class,
          () -> new IncrementalTrioDigester(TINY).collectChunkBlocks(db, 1));
    }
  }

  @Test
  void aStorePrunedPastTheChunkIsRefusedNotAnEmptyChunk(@TempDir Path dir) {
    try (ImmutableDb db = store(dir.resolve("db"))) {
      db.pruneBelow(20); // drops chunks 0 and 1; first retained block is the one at slot 20
      assertThrows(
          IllegalStateException.class,
          () -> new IncrementalTrioDigester(TINY).collectChunkBlocks(db, 1));
    }
  }

  @Test
  void anIntactStoreStillYieldsTheChunkBlocks(@TempDir Path dir) {
    try (ImmutableDb db = store(dir.resolve("db"))) {
      assertEquals(2, new IncrementalTrioDigester(TINY).collectChunkBlocks(db, 1).size());
    }
  }
}
