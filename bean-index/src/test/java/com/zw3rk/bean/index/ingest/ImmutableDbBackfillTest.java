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
package com.zw3rk.bean.index.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.OffHeapIndex;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Offline backfill from the settled block store, exercised over a real {@link ImmutableDb}. */
final class ImmutableDbBackfillTest {

  @TempDir Path dir;

  /** A test decoder that turns a stored block into an empty-bodied IngestBlock from its header. */
  private static final ImmutableDbBackfill.BlockDecoder STUB =
      sb ->
          Optional.of(
              new IngestBlock(new IndexPoint(sb.slotNo(), sb.hash()), sb.blockNo(), List.of()));

  @Test
  void backfillsEverySettledBlockInOrder() {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("imm.dat"))) {
      db.append(10, 100, Fixtures.hash32(0xA), new byte[] {1}, new byte[] {2});
      db.append(11, 200, Fixtures.hash32(0xB), new byte[] {1}, new byte[] {2});
      db.append(12, 300, Fixtures.hash32(0xC), new byte[] {1}, new byte[] {2});

      InMemoryIndex idx = new InMemoryIndex();
      long applied = ImmutableDbBackfill.run(db, new IndexIngestor(idx), STUB);

      assertEquals(3, applied);
      assertEquals(new IndexPoint(300, Fixtures.hash32(0xC)), idx.tip().orElseThrow());
    }
  }

  @Test
  void foldsEverySettledBlockIntoAnOffHeapIndexThroughTheSink() throws IOException {
    // The --off-heap-dir core: the backfill folds into an OffHeapIndex via the Consumer sink
    // (no on-heap IndexIngestor), bounded heap (#115).
    try (ImmutableDb db = new ImmutableDb(dir.resolve("imm-off.dat"));
        OffHeapIndex off = new OffHeapIndex(dir.resolve("offheap"), 1024)) {
      db.append(10, 100, Fixtures.hash32(0xA), new byte[] {1}, new byte[] {2});
      db.append(11, 200, Fixtures.hash32(0xB), new byte[] {1}, new byte[] {2});
      db.append(12, 300, Fixtures.hash32(0xC), new byte[] {1}, new byte[] {2});

      long applied = ImmutableDbBackfill.run(db, off::apply, STUB, null);

      assertEquals(3, applied);
      assertEquals(new IndexPoint(300, Fixtures.hash32(0xC)), off.tip().orElseThrow());
    }
  }

  @Test
  void skipsBlocksTheDecoderRejects() {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("imm2.dat"))) {
      db.append(0, 100, Fixtures.hash32(0xA), new byte[] {1}, new byte[] {2});
      db.append(1, 200, Fixtures.hash32(0xB), new byte[] {1}, new byte[] {2});

      InMemoryIndex idx = new InMemoryIndex();
      ImmutableDbBackfill.BlockDecoder skipFirst =
          sb ->
              sb.blockNo() == 0
                  ? Optional.empty()
                  : Optional.of(
                      new IngestBlock(
                          new IndexPoint(sb.slotNo(), sb.hash()), sb.blockNo(), List.of()));
      assertEquals(1, ImmutableDbBackfill.run(db, new IndexIngestor(idx), skipFirst));
      assertEquals(new IndexPoint(200, Fixtures.hash32(0xB)), idx.tip().orElseThrow());
    }
  }

  @Test
  void resumeAfterFoldsOnlyThePostSnapshotTail() {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("imm4.dat"))) {
      db.append(10, 100, Fixtures.hash32(0xA), new byte[] {1}, new byte[] {2});
      db.append(11, 200, Fixtures.hash32(0xB), new byte[] {1}, new byte[] {2});
      db.append(12, 300, Fixtures.hash32(0xC), new byte[] {1}, new byte[] {2});

      // The index was seeded from a snapshot anchored at slot 200 (block 0xB): skip ≤ 200.
      InMemoryIndex idx = new InMemoryIndex();
      idx.restoreFromSnapshot(
          List.of(), new IndexPoint(200, Fixtures.hash32(0xB)), Map.of(), Map.of(), Map.of());
      IndexPoint resumeAfter = new IndexPoint(200, Fixtures.hash32(0xB));

      long applied = ImmutableDbBackfill.run(db, new IndexIngestor(idx), STUB, resumeAfter);

      assertEquals(1, applied, "only the slot-300 block follows the snapshot point");
      assertEquals(new IndexPoint(300, Fixtures.hash32(0xC)), idx.tip().orElseThrow());
    }
  }

  @Test
  void emptyStoreBackfillsNothing() {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("imm3.dat"))) {
      assertEquals(0, ImmutableDbBackfill.run(db, new IndexIngestor(new InMemoryIndex())));
    }
  }
}
