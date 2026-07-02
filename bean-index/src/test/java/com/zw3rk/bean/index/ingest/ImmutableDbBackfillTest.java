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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.OffHeapIndex;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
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
  void liveFollowFoldsTheWholeDbWhenAlreadyCaughtUp() {
    // #129: runLive with the writer already done folds the existing window and terminates.
    try (ImmutableDb db = new ImmutableDb(dir.resolve("imm-live1.dat"))) {
      db.append(10, 100, Fixtures.hash32(0xA), new byte[] {1}, new byte[] {2});
      db.append(11, 200, Fixtures.hash32(0xB), new byte[] {1}, new byte[] {2});
      db.append(12, 300, Fixtures.hash32(0xC), new byte[] {1}, new byte[] {2});

      List<IngestBlock> folded = new ArrayList<>();
      long applied = ImmutableDbBackfill.runLive(db, folded::add, STUB, () -> false, 0);

      assertEquals(3, applied);
      assertEquals(3, folded.size());
      assertEquals(300, folded.get(2).point().slot());
    }
  }

  @Test
  void liveFollowFoldsBlocksAppendedAfterTheFoldStarts() {
    // #129: the heart of fold-during-sync — blocks that land WHILE the fold is running get folded.
    // Drive the growth deterministically through the `syncing` poll (a block appended per poll),
    // so the test exercises the multi-pass live loop with no threads / no timing flakiness.
    try (ImmutableDb db = new ImmutableDb(dir.resolve("imm-live2.dat"))) {
      db.append(
          0, 0, Fixtures.hash32(0), new byte[] {1}, new byte[] {2}); // 1 block before the fold

      List<IngestBlock> folded = new ArrayList<>();
      int[] toAppend = {3}; // append 3 more, one per "still syncing" poll, then signal done
      BooleanSupplier syncing =
          () -> {
            if (toAppend[0] == 0) {
              return false;
            }
            long n = 4 - toAppend[0]; // 1, 2, 3
            db.append(n, n * 10, Fixtures.hash32((int) n), new byte[] {1}, new byte[] {2});
            toAppend[0]--;
            return true;
          };

      long applied = ImmutableDbBackfill.runLive(db, folded::add, STUB, syncing, 0);

      assertEquals(4, applied); // the pre-existing block + the 3 appended during the live fold
      assertEquals(List.of(0L, 1L, 2L, 3L), folded.stream().map(b -> b.blockNo()).toList());
    }
  }

  @Test
  void liveFollowFoldsBlocksFromAConcurrentWriter() throws InterruptedException {
    // #143 (fold-during-sync): a WRITER thread appends to the ImmutableDb — as the from-genesis
    // sync
    // does — while runLive folds it CONCURRENTLY on this thread. Proves the shared-instance design
    // is
    // safe: ImmutableDb's synchronized append + lock-free atNumber/tip/size reads, and runLive
    // following the growing tip. The outcome is deterministic (every appended block folded, in
    // order)
    // however the two threads interleave.
    try (ImmutableDb db = new ImmutableDb(dir.resolve("imm-concurrent.dat"))) {
      int n = 3000;
      AtomicBoolean syncing = new AtomicBoolean(true);
      Thread writer =
          new Thread(
              () -> {
                for (long i = 0; i < n; i++) {
                  db.append(i, i * 10, Fixtures.hash32((int) i), new byte[] {1}, new byte[] {2});
                  if (i % 200 == 0) {
                    try {
                      Thread.sleep(1); // pace the writer so the reader truly follows a growing tip
                    } catch (InterruptedException e) {
                      Thread.currentThread().interrupt();
                    }
                  }
                }
                syncing.set(false);
              });
      List<IngestBlock> folded = Collections.synchronizedList(new ArrayList<>());
      writer.start();
      long applied = ImmutableDbBackfill.runLive(db, folded::add, STUB, syncing::get, 1);
      writer.join();

      assertEquals(n, applied, "every concurrently-appended block was folded live");
      assertEquals(n, folded.size());
      for (int i = 0; i < n; i++) {
        assertEquals((long) i, folded.get(i).blockNo(), "folded in contiguous block order");
      }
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
  void resumeAfterAtSettledTipSkipsScanWithoutDecoding() {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("imm-caught-up.dat"))) {
      db.append(10, 100, Fixtures.hash32(0xA), new byte[] {1}, new byte[] {2});
      db.append(11, 200, Fixtures.hash32(0xB), new byte[] {1}, new byte[] {2});
      db.append(12, 300, Fixtures.hash32(0xC), new byte[] {1}, new byte[] {2});

      AtomicInteger decoded = new AtomicInteger();
      ImmutableDbBackfill.BlockDecoder counting =
          sb -> {
            decoded.incrementAndGet();
            return STUB.decode(sb);
          };

      long applied =
          ImmutableDbBackfill.run(
              db,
              new IndexIngestor(new InMemoryIndex()),
              counting,
              new IndexPoint(300, Fixtures.hash32(0xC)));

      assertEquals(0, applied, "no settled tail follows the seeded tip");
      assertEquals(0, decoded.get(), "caught-up startup should not scan and decode the full DB");
    }
  }

  @Test
  void runUntilFoldsOnlyTheRequestedTail() {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("imm-until.dat"))) {
      db.append(10, 100, Fixtures.hash32(0xA), new byte[] {1}, new byte[] {2});
      db.append(11, 200, Fixtures.hash32(0xB), new byte[] {1}, new byte[] {2});
      db.append(12, 300, Fixtures.hash32(0xC), new byte[] {1}, new byte[] {2});

      List<IngestBlock> folded = new ArrayList<>();
      long applied =
          ImmutableDbBackfill.runUntil(
              db,
              folded::add,
              STUB,
              new IndexPoint(100, Fixtures.hash32(0xA)),
              new IndexPoint(200, Fixtures.hash32(0xB)));

      assertEquals(1, applied);
      assertEquals(List.of(11L), folded.stream().map(IngestBlock::blockNo).toList());
    }
  }

  @Test
  void runUntilRequiresTheTargetPointInImmutableDb() {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("imm-until-missing.dat"))) {
      db.append(10, 100, Fixtures.hash32(0xA), new byte[] {1}, new byte[] {2});

      assertThrows(
          IllegalStateException.class,
          () ->
              ImmutableDbBackfill.runUntil(
                  db,
                  block -> {},
                  STUB,
                  new IndexPoint(100, Fixtures.hash32(0xA)),
                  new IndexPoint(200, Fixtures.hash32(0xB))));
    }
  }

  @Test
  void runUntilRequiresDecoderToProduceTheTargetBlock() {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("imm-until-skipped-target.dat"))) {
      db.append(10, 100, Fixtures.hash32(0xA), new byte[] {1}, new byte[] {2});
      db.append(11, 200, Fixtures.hash32(0xB), new byte[] {1}, new byte[] {2});
      ImmutableDbBackfill.BlockDecoder skipTarget =
          sb -> sb.blockNo() == 11 ? Optional.empty() : STUB.decode(sb);

      assertThrows(
          IllegalStateException.class,
          () ->
              ImmutableDbBackfill.runUntil(
                  db,
                  block -> {},
                  skipTarget,
                  null,
                  new IndexPoint(200, Fixtures.hash32(0xB))));
    }
  }

  @Test
  void emptyStoreBackfillsNothing() {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("imm3.dat"))) {
      assertEquals(0, ImmutableDbBackfill.run(db, new IndexIngestor(new InMemoryIndex())));
    }
  }

  @Test
  void boundedRunFoldsOnlyUpToTheInclusiveUpperBound() {
    // The accounting bootstrap catch-up (§W2c): fold the settled store only up to a persisted index
    // tip T (here the slot-200 block), leaving the tail beyond T for the caller's continuation.
    try (ImmutableDb db = new ImmutableDb(dir.resolve("imm-bounded.dat"))) {
      db.append(10, 100, Fixtures.hash32(0xA), new byte[] {1}, new byte[] {2});
      db.append(11, 200, Fixtures.hash32(0xB), new byte[] {1}, new byte[] {2});
      db.append(12, 300, Fixtures.hash32(0xC), new byte[] {1}, new byte[] {2});

      List<IngestBlock> folded = new ArrayList<>();
      long applied =
          ImmutableDbBackfill.run(
              db,
              folded::add,
              STUB, /* resumeAfter */
              null,
              new IndexPoint(200, Fixtures.hash32(0xB)));

      assertEquals(
          2, applied, "folds through the slot-200 block (inclusive), stops before slot 300");
      assertEquals(List.of(100L, 200L), folded.stream().map(b -> b.point().slot()).toList());
    }
  }

  @Test
  void boundedRunHonoursBothResumeAfterAndUpperBound() {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("imm-bounded2.dat"))) {
      db.append(10, 100, Fixtures.hash32(0xA), new byte[] {1}, new byte[] {2});
      db.append(11, 200, Fixtures.hash32(0xB), new byte[] {1}, new byte[] {2});
      db.append(12, 300, Fixtures.hash32(0xC), new byte[] {1}, new byte[] {2});
      db.append(13, 400, Fixtures.hash32(0xD), new byte[] {1}, new byte[] {2});

      List<IngestBlock> folded = new ArrayList<>();
      long applied =
          ImmutableDbBackfill.run(
              db,
              folded::add,
              STUB,
              new IndexPoint(100, Fixtures.hash32(0xA)), // resumeAfter (exclusive)
              new IndexPoint(300, Fixtures.hash32(0xC))); // upToInclusive

      assertEquals(2, applied, "folds the (100, 300] window: slots 200 and 300 only");
      assertEquals(List.of(200L, 300L), folded.stream().map(b -> b.point().slot()).toList());
    }
  }

  @Test
  void boundedRunWithNullUpperBoundFoldsTheWholeTail() {
    // upToInclusive == null is the plain overload: fold through the settled tip.
    try (ImmutableDb db = new ImmutableDb(dir.resolve("imm-bounded3.dat"))) {
      db.append(10, 100, Fixtures.hash32(0xA), new byte[] {1}, new byte[] {2});
      db.append(11, 200, Fixtures.hash32(0xB), new byte[] {1}, new byte[] {2});

      List<IngestBlock> folded = new ArrayList<>();
      long applied = ImmutableDbBackfill.run(db, folded::add, STUB, null, null);

      assertEquals(2, applied);
      assertEquals(List.of(100L, 200L), folded.stream().map(b -> b.point().slot()).toList());
    }
  }
}
