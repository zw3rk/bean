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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.OffHeapIndex;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.api.SettledBlockReader;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Offline backfill from the settled block store through its read-only provider boundary. */
final class ImmutableDbBackfillTest {

  @TempDir Path dir;

  /** A test decoder that turns a stored block into an empty-bodied IngestBlock from its header. */
  private static final ImmutableDbBackfill.BlockDecoder STUB =
      block ->
          Optional.of(
              new IngestBlock(
                  new IndexPoint(block.point().slot(), block.point().hash()),
                  block.blockNumber(),
                  List.of()));

  @Test
  void backfillsEverySettledBlockInOrder() {
    try (SettledBlockReader reader =
        reader(
            "imm.dat",
            db -> {
              db.append(10, 100, Fixtures.hash32(0xA), new byte[] {1}, new byte[] {2});
              db.append(11, 200, Fixtures.hash32(0xB), new byte[] {1}, new byte[] {2});
              db.append(12, 300, Fixtures.hash32(0xC), new byte[] {1}, new byte[] {2});
            })) {

      InMemoryIndex idx = new InMemoryIndex();
      long applied = ImmutableDbBackfill.run(reader, new IndexIngestor(idx), STUB);

      assertEquals(3, applied);
      assertEquals(new IndexPoint(300, Fixtures.hash32(0xC)), idx.tip().orElseThrow());
    }
  }

  @Test
  void passesWholeBlockBytesVerbatimAndLeavesTheBorrowedReaderOpen() {
    byte[] tag24Body = new byte[] {(byte) 0xD8, 0x18, 0x41, 0x00};
    try (SettledBlockReader reader =
        reader(
            "imm-verbatim.dat",
            db -> db.append(10, 100, Fixtures.hash32(0xA), new byte[] {(byte) 0x81}, tag24Body))) {
      List<byte[]> seen = new ArrayList<>();
      ImmutableDbBackfill.BlockDecoder capture =
          block -> {
            seen.add(block.bodyCbor());
            return STUB.decode(block);
          };

      assertEquals(
          1, ImmutableDbBackfill.run(reader, new IndexIngestor(new InMemoryIndex()), capture));
      assertArrayEquals(tag24Body, seen.getFirst());
      assertEquals(1, reader.size(), "the backfill borrows and must not close the reader");
    }
  }

  @Test
  void foldsATerminalLongMaxValueBlockNumberWithoutOverflow() {
    try (SettledBlockReader reader =
        reader(
            "imm-terminal.dat",
            db ->
                db.append(
                    Long.MAX_VALUE, 100, Fixtures.hash32(0xA), new byte[] {1}, new byte[] {2}))) {
      List<IngestBlock> folded = new ArrayList<>();

      assertEquals(1, ImmutableDbBackfill.run(reader, folded::add, STUB, null));
      assertEquals(Long.MAX_VALUE, folded.getFirst().blockNo());
    }
  }

  @Test
  void foldsEverySettledBlockIntoAnOffHeapIndexThroughTheSink() throws IOException {
    // The --off-heap-dir core: the backfill folds into an OffHeapIndex via the Consumer sink
    // (no on-heap IndexIngestor), bounded heap (#115).
    try (SettledBlockReader reader =
            reader(
                "imm-off.dat",
                db -> {
                  db.append(10, 100, Fixtures.hash32(0xA), new byte[] {1}, new byte[] {2});
                  db.append(11, 200, Fixtures.hash32(0xB), new byte[] {1}, new byte[] {2});
                  db.append(12, 300, Fixtures.hash32(0xC), new byte[] {1}, new byte[] {2});
                });
        OffHeapIndex off = new OffHeapIndex(dir.resolve("offheap"), 1024)) {
      long applied = ImmutableDbBackfill.run(reader, off::apply, STUB, null);

      assertEquals(3, applied);
      assertEquals(new IndexPoint(300, Fixtures.hash32(0xC)), off.tip().orElseThrow());
    }
  }

  @Test
  void skipsBlocksTheDecoderRejects() {
    try (SettledBlockReader reader =
        reader(
            "imm2.dat",
            db -> {
              db.append(0, 100, Fixtures.hash32(0xA), new byte[] {1}, new byte[] {2});
              db.append(1, 200, Fixtures.hash32(0xB), new byte[] {1}, new byte[] {2});
            })) {

      InMemoryIndex idx = new InMemoryIndex();
      ImmutableDbBackfill.BlockDecoder skipFirst =
          block ->
              block.blockNumber() == 0
                  ? Optional.empty()
                  : Optional.of(
                      new IngestBlock(
                          new IndexPoint(block.point().slot(), block.point().hash()),
                          block.blockNumber(),
                          List.of()));
      assertEquals(1, ImmutableDbBackfill.run(reader, new IndexIngestor(idx), skipFirst));
      assertEquals(new IndexPoint(200, Fixtures.hash32(0xB)), idx.tip().orElseThrow());
    }
  }

  @Test
  void resumeAfterFoldsOnlyThePostSnapshotTail() {
    try (SettledBlockReader reader =
        reader(
            "imm4.dat",
            db -> {
              db.append(10, 100, Fixtures.hash32(0xA), new byte[] {1}, new byte[] {2});
              db.append(11, 200, Fixtures.hash32(0xB), new byte[] {1}, new byte[] {2});
              db.append(12, 300, Fixtures.hash32(0xC), new byte[] {1}, new byte[] {2});
            })) {

      // The index was seeded from a snapshot anchored at slot 200 (block 0xB): skip ≤ 200.
      InMemoryIndex idx = new InMemoryIndex();
      idx.restoreFromSnapshot(
          List.of(), new IndexPoint(200, Fixtures.hash32(0xB)), Map.of(), Map.of(), Map.of());
      IndexPoint resumeAfter = new IndexPoint(200, Fixtures.hash32(0xB));

      long applied = ImmutableDbBackfill.run(reader, new IndexIngestor(idx), STUB, resumeAfter);

      assertEquals(1, applied, "only the slot-300 block follows the snapshot point");
      assertEquals(new IndexPoint(300, Fixtures.hash32(0xC)), idx.tip().orElseThrow());
    }
  }

  @Test
  void resumeAfterAtSettledTipSkipsScanWithoutDecoding() {
    try (SettledBlockReader reader =
        reader(
            "imm-caught-up.dat",
            db -> {
              db.append(10, 100, Fixtures.hash32(0xA), new byte[] {1}, new byte[] {2});
              db.append(11, 200, Fixtures.hash32(0xB), new byte[] {1}, new byte[] {2});
              db.append(12, 300, Fixtures.hash32(0xC), new byte[] {1}, new byte[] {2});
            })) {

      AtomicInteger decoded = new AtomicInteger();
      ImmutableDbBackfill.BlockDecoder counting =
          sb -> {
            decoded.incrementAndGet();
            return STUB.decode(sb);
          };

      long applied =
          ImmutableDbBackfill.run(
              reader,
              new IndexIngestor(new InMemoryIndex()),
              counting,
              new IndexPoint(300, Fixtures.hash32(0xC)));

      assertEquals(0, applied, "no settled tail follows the seeded tip");
      assertEquals(0, decoded.get(), "caught-up startup should not scan and decode the full DB");
    }
  }

  @Test
  void runUntilFoldsOnlyTheRequestedTail() {
    try (SettledBlockReader reader =
        reader(
            "imm-until.dat",
            db -> {
              db.append(10, 100, Fixtures.hash32(0xA), new byte[] {1}, new byte[] {2});
              db.append(11, 200, Fixtures.hash32(0xB), new byte[] {1}, new byte[] {2});
              db.append(12, 300, Fixtures.hash32(0xC), new byte[] {1}, new byte[] {2});
            })) {

      List<IngestBlock> folded = new ArrayList<>();
      long applied =
          ImmutableDbBackfill.runUntil(
              reader,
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
    try (SettledBlockReader reader =
        reader(
            "imm-until-missing.dat",
            db -> db.append(10, 100, Fixtures.hash32(0xA), new byte[] {1}, new byte[] {2}))) {

      assertThrows(
          IllegalStateException.class,
          () ->
              ImmutableDbBackfill.runUntil(
                  reader,
                  block -> {},
                  STUB,
                  new IndexPoint(100, Fixtures.hash32(0xA)),
                  new IndexPoint(200, Fixtures.hash32(0xB))));
    }
  }

  @Test
  void runUntilRejectsAHashAtTheWrongSlot() {
    try (SettledBlockReader reader =
        reader(
            "imm-until-slot-mismatch.dat",
            db -> db.append(10, 100, Fixtures.hash32(0xA), new byte[] {1}, new byte[] {2}))) {

      assertThrows(
          IllegalStateException.class,
          () ->
              ImmutableDbBackfill.runUntil(
                  reader, block -> {}, STUB, null, new IndexPoint(101, Fixtures.hash32(0xA))));
    }
  }

  @Test
  void runUntilRequiresDecoderToProduceTheTargetBlock() {
    try (SettledBlockReader reader =
        reader(
            "imm-until-skipped-target.dat",
            db -> {
              db.append(10, 100, Fixtures.hash32(0xA), new byte[] {1}, new byte[] {2});
              db.append(11, 200, Fixtures.hash32(0xB), new byte[] {1}, new byte[] {2});
            })) {
      ImmutableDbBackfill.BlockDecoder skipTarget =
          block -> block.blockNumber() == 11 ? Optional.empty() : STUB.decode(block);

      assertThrows(
          IllegalStateException.class,
          () ->
              ImmutableDbBackfill.runUntil(
                  reader,
                  block -> {},
                  skipTarget,
                  null,
                  new IndexPoint(200, Fixtures.hash32(0xB))));
    }
  }

  @Test
  void emptyStoreBackfillsNothing() {
    try (SettledBlockReader reader = reader("imm3.dat", db -> {})) {
      assertEquals(0, ImmutableDbBackfill.run(reader, new IndexIngestor(new InMemoryIndex())));
    }
  }

  @Test
  void boundedRunFoldsOnlyUpToTheInclusiveUpperBound() {
    // The accounting bootstrap catch-up (§W2c): fold the settled store only up to a persisted index
    // tip T (here the slot-200 block), leaving the tail beyond T for the caller's continuation.
    try (SettledBlockReader reader =
        reader(
            "imm-bounded.dat",
            db -> {
              db.append(10, 100, Fixtures.hash32(0xA), new byte[] {1}, new byte[] {2});
              db.append(11, 200, Fixtures.hash32(0xB), new byte[] {1}, new byte[] {2});
              db.append(12, 300, Fixtures.hash32(0xC), new byte[] {1}, new byte[] {2});
            })) {

      List<IngestBlock> folded = new ArrayList<>();
      long applied =
          ImmutableDbBackfill.run(
              reader,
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
    try (SettledBlockReader reader =
        reader(
            "imm-bounded2.dat",
            db -> {
              db.append(10, 100, Fixtures.hash32(0xA), new byte[] {1}, new byte[] {2});
              db.append(11, 200, Fixtures.hash32(0xB), new byte[] {1}, new byte[] {2});
              db.append(12, 300, Fixtures.hash32(0xC), new byte[] {1}, new byte[] {2});
              db.append(13, 400, Fixtures.hash32(0xD), new byte[] {1}, new byte[] {2});
            })) {

      List<IngestBlock> folded = new ArrayList<>();
      long applied =
          ImmutableDbBackfill.run(
              reader,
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
    try (SettledBlockReader reader =
        reader(
            "imm-bounded3.dat",
            db -> {
              db.append(10, 100, Fixtures.hash32(0xA), new byte[] {1}, new byte[] {2});
              db.append(11, 200, Fixtures.hash32(0xB), new byte[] {1}, new byte[] {2});
            })) {

      List<IngestBlock> folded = new ArrayList<>();
      long applied = ImmutableDbBackfill.run(reader, folded::add, STUB, null, null);

      assertEquals(2, applied);
      assertEquals(List.of(100L, 200L), folded.stream().map(b -> b.point().slot()).toList());
    }
  }

  private SettledBlockReader reader(String name, Consumer<ImmutableDb> seed) {
    Path root = dir.resolve(name);
    try (ImmutableDb writer = new ImmutableDb(root)) {
      seed.accept(writer);
    }
    return SettledBlockReader.open(root);
  }
}
