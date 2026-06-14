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
package com.zw3rk.bean.node.bench;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Spec for {@link CorpusExportMain}: it walks a settled {@code ImmutableDb} by block number, copies
 * block bytes verbatim into a corpus, and records the predecessor of the first block as the
 * corpus's snapshot point — then the corpus loads back byte-for-byte.
 */
class CorpusExportMainTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  @Test
  void exportsAContiguousRangeAndRecordsTheSnapshotPredecessor(@TempDir Path dir)
      throws IOException {
    Path immutable = dir.resolve("immutable");
    try (ImmutableDb db = new ImmutableDb(immutable)) {
      // A 4-block chain (block numbers must be contiguous from the baseline).
      for (int i = 1; i <= 4; i++) {
        db.append(i, i * 10L, filled(32, i), filled(4, i), filled(8, i * 16));
      }
    }

    Path out = dir.resolve("corpus");
    long n = CorpusExportMain.run(immutable, out, 2, 2, "preprod", "testcommit", "2026-06-14");
    assertEquals(2, n, "exported blocks #2 and #3");

    try (BlockCorpus c = BlockCorpus.load(out)) {
      assertEquals(2, c.size());
      // Block #2.
      assertEquals(20, c.slot(0));
      assertEquals(2, c.blockNo(0));
      assertArrayEquals(filled(8, 32), c.raw(0));
      // Block #3.
      assertEquals(30, c.slot(1));
      assertEquals(3, c.blockNo(1));
      assertArrayEquals(filled(8, 48), c.raw(1));
      // Snapshot point = predecessor block #1.
      assertEquals(10, c.snapshotSlot());
      assertArrayEquals(filled(32, 1), c.snapshotHash());
      // Tip = last exported block #3.
      assertEquals(30, c.tipSlot());
      assertEquals(3, c.tipBlockNo());
      assertArrayEquals(filled(32, 3), c.tipHash());
      assertEquals("preprod", c.network());
    }
  }

  @Test
  void stopsAtTheEndOfTheStoreWhenCountExceedsAvailable(@TempDir Path dir) throws IOException {
    Path immutable = dir.resolve("immutable");
    try (ImmutableDb db = new ImmutableDb(immutable)) {
      for (int i = 1; i <= 3; i++) {
        db.append(i, i * 10L, filled(32, i), filled(4, i), filled(8, i));
      }
    }
    Path out = dir.resolve("corpus");
    // Ask for 100 from block 2, but only #2 and #3 exist.
    long n = CorpusExportMain.run(immutable, out, 2, 100, "preview", "c", "2026-06-14");
    assertEquals(2, n);
    try (BlockCorpus c = BlockCorpus.load(out)) {
      assertEquals(2, c.size());
    }
  }
}
