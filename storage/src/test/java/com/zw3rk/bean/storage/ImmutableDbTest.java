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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.management.UnixOperatingSystemMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.OperatingSystemMXBean;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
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
    h[30] = (byte) (b >> 8); // keep hashes unique past 255 blocks (prune/concurrency tests)
    return h;
  }

  /** A store that seals after every block (< one record ≈ 64 B) — one block per segment. */
  private static ImmutableDb perBlockSegments(Path store) {
    return new ImmutableDb(store, new SealPolicy(40, 0, 0));
  }

  private static byte[] body(int b) {
    return new byte[] {(byte) b, (byte) (b + 1), (byte) (b + 2)};
  }

  private static byte[] header(int b) {
    return new byte[] {(byte) (b + 100)};
  }

  private static void writeSegment(
      Path store, int segmentId, long blockNo, long slotNo, byte[] blockHash) throws Exception {
    Files.createDirectories(store);
    Path segment = store.resolve("seg-" + String.format("%08d", segmentId) + ".dat");
    try (Segment writer = new Segment(segmentId, segment)) {
      writer.scan();
      writer.append(blockNo, slotNo, blockHash, header((int) blockNo), body((int) blockNo));
    }
  }

  /**
   * Write one segment holding the given {@code {blockNo, slotNo}} records verbatim, bypassing
   * {@link ImmutableDb#append}'s ordering contract — the only way to stage the malformed settled
   * history a strict read-only open has to reject.
   */
  private static void writeSegmentRecords(Path store, int segmentId, long[][] records)
      throws Exception {
    Files.createDirectories(store);
    Path segment = store.resolve("seg-" + String.format("%08d", segmentId) + ".dat");
    try (Segment writer = new Segment(segmentId, segment)) {
      writer.scan();
      int marker = 0;
      for (long[] record : records) {
        writer.append(record[0], record[1], hash(marker), header(marker), body(marker));
        marker++;
      }
    }
  }

  /** Like {@link #writeSegmentRecords(Path, int, long[][])} with caller-chosen stored bodies. */
  private static void writeSegmentRecords(
      Path store, int segmentId, long[][] records, byte[][] bodies) throws Exception {
    Files.createDirectories(store);
    Path segment = store.resolve("seg-" + String.format("%08d", segmentId) + ".dat");
    try (Segment writer = new Segment(segmentId, segment)) {
      writer.scan();
      for (int i = 0; i < records.length; i++) {
        writer.append(records[i][0], records[i][1], hash(i), header(i), bodies[i]);
      }
    }
  }

  /** A stored {@code [arm, block]} body: arm 0 is a Byron EBB, arm 1 a Byron main block. */
  private static byte[] eraBody(int arm) {
    return new byte[] {(byte) 0x82, (byte) arm, 0x00};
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
      assertEquals(OptionalLong.of(1), db.blockNo(hash(1)));
      assertTrue(db.blockNo(hash(99)).isEmpty());
      assertEquals(2, db.size());
    }
  }

  @Test
  void writableDuplicateHashAdvancesTipAndSurvivesFallbackReopen(@TempDir Path dir) {
    Path store = dir.resolve("immutable");
    byte[] repeatedHash = hash(7);
    try (ImmutableDb db = new ImmutableDb(store)) {
      db.append(0, 100, repeatedHash, header(0), body(0));
      db.append(1, 200, repeatedHash, header(1), body(1));

      assertDuplicateHashFrontier(db, repeatedHash);
    }

    assertThrows(
        IllegalArgumentException.class,
        () -> {
          try (ImmutableDb ignored = ImmutableDb.openReadOnly(store, 2)) {
            // Bounded diagnostics remain fail-closed even for a writable-compatible legacy store.
          }
        });

    try (ImmutableDb reopened = new ImmutableDb(store)) {
      assertDuplicateHashFrontier(reopened, repeatedHash);

      reopened.append(2, 300, hash(8), header(2), body(2));
      assertEquals(2, reopened.size(), "size remains the distinct-hash count");
      assertEquals(2, reopened.next(repeatedHash).orElseThrow().blockNo());
    }
  }

  private static void assertDuplicateHashFrontier(ImmutableDb db, byte[] repeatedHash) {
    assertEquals(1, db.size(), "duplicate hashes do not increase the distinct-hash count");
    assertEquals(1, db.tip().orElseThrow().blockNo(), "the last physical record remains the tip");
    assertEquals(
        OptionalLong.of(1), db.blockNo(repeatedHash), "hash lookup resolves to the last use");
    assertEquals(
        0, db.next(null).orElseThrow().blockNo(), "origin still resolves the first record");
    assertTrue(db.next(repeatedHash).isEmpty(), "the repeated hash identifies the current tip");
    assertEquals(0, db.atNumber(0).orElseThrow().blockNo());
    assertEquals(1, db.atNumber(1).orElseThrow().blockNo());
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
  void tipNumberIsACheapNoDiskAccessor(@TempDir Path dir) {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("immutable"))) {
      assertTrue(db.tipNumber().isEmpty(), "an empty store has no tip number");
      db.append(0, 100, hash(0), header(0), body(0));
      assertEquals(OptionalLong.of(0), db.tipNumber());
      db.append(1, 200, hash(1), header(1), body(1));
      assertEquals(OptionalLong.of(1), db.tipNumber(), "tip number tracks the last append");
    }
  }

  @Test
  void tipSlotIsACheapNoDiskAccessorForTheDurableFrontier(@TempDir Path dir) {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("immutable"))) {
      assertTrue(db.tipSlot().isEmpty(), "an empty store has no durable tip slot");
      db.append(0, 100, hash(0), header(0), body(0));
      assertEquals(
          OptionalLong.of(100), db.tipSlot(), "tip slot is the last appended block's slot");
      db.append(1, 200, hash(1), header(1), body(1));
      assertEquals(
          OptionalLong.of(200), db.tipSlot(), "tip slot tracks the durable settled frontier");
    }
  }

  @Test
  void deferredAppendDoesNotAdvanceTheDurableFrontierUntilForce(@TempDir Path dir) {
    Path store = dir.resolve("immutable");
    try (ImmutableDb db = new ImmutableDb(store)) {
      db.append(0, 100, hash(0), header(0), body(0));
      db.append(1, 200, hash(1), header(1), body(1), false);

      assertEquals(OptionalLong.of(1), db.tipNumber(), "live progress includes the append");
      assertEquals(1, db.tip().orElseThrow().blockNo(), "the live block remains readable");
      assertEquals(OptionalLong.of(100), db.tipSlot(), "the durable slot stops before the append");
      assertEquals(0, db.durableTip().orElseThrow().blockNo());

      db.sync();

      assertEquals(OptionalLong.of(200), db.tipSlot());
      assertEquals(1, db.durableTip().orElseThrow().blockNo());
    }

    try (ImmutableDb reopened = new ImmutableDb(store)) {
      assertEquals(1, reopened.durableTip().orElseThrow().blockNo());
      assertEquals(OptionalLong.of(200), reopened.tipSlot());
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
  void deferredSyncForcesEveryDirtySegmentAcrossRollover(@TempDir Path dir) {
    try (ImmutableDb db = perBlockSegments(dir.resolve("immutable"))) {
      db.append(0, 100, hash(0), header(0), body(0), false);
      db.append(1, 200, hash(1), header(1), body(1), false);

      db.sync();

      assertEquals(2, db.fsyncCount(), "both dirty segment channels must be forced");
    }
  }

  @Test
  void deferredSyncDoesNotReforceACleanSealedSegment(@TempDir Path dir) {
    try (ImmutableDb db = perBlockSegments(dir.resolve("immutable"))) {
      db.append(0, 100, hash(0), header(0), body(0), true);
      db.append(1, 200, hash(1), header(1), body(1), false);

      db.sync();

      assertEquals(2, db.fsyncCount(), "a valid clean segment plus dirty tail remains live");
    }
  }

  @Test
  void appendedBlocksSurviveReopenWithoutAnExplicitClose(@TempDir Path dir) {
    Path file = dir.resolve("immutable");
    // The first instance appends but is never closed (an abrupt stop). append() fsyncs each block,
    // so rebuildIndex must recover them all on reopen — a durability check distinct from the
    // close-then-reopen path (review C-2/M-12).
    ImmutableDb first = new ImmutableDb(file);
    for (int i = 0; i < 5; i++) {
      first.append(i, 100L + i, hash(i), header(i), body(i));
    }
    // deliberately no first.close()
    try (ImmutableDb reopened = new ImmutableDb(file)) {
      assertEquals(5, reopened.size());
      assertEquals(4, reopened.tip().orElseThrow().blockNo());
      for (int i = 0; i < 5; i++) {
        assertArrayEquals(body(i), reopened.get(hash(i)).orElseThrow().body());
      }
    }
  }

  @Test
  void servesConcurrentReadsWhileAppending(@TempDir Path dir) throws Exception {
    // Reads must stay consistent while the chain settles concurrently (review P9/M-12: there were
    // no concurrency tests). Reader threads hammer tip/atNumber/get while a writer appends.
    int n = 200;
    try (ImmutableDb db = new ImmutableDb(dir.resolve("immutable"))) {
      AtomicReference<Throwable> failure = new AtomicReference<>();
      AtomicBoolean appending = new AtomicBoolean(true);
      List<Thread> readers = new ArrayList<>();
      for (int r = 0; r < 4; r++) {
        Thread reader =
            new Thread(
                () -> {
                  try {
                    while (appending.get()) {
                      db.tip()
                          .flatMap(t -> db.atNumber(t.blockNo()))
                          .ifPresent(
                              b ->
                                  assertArrayEquals(
                                      body((int) b.blockNo()),
                                      b.body(),
                                      "a settled block read concurrently must be intact"));
                    }
                  } catch (Throwable e) {
                    failure.set(e);
                  }
                });
        reader.start();
        readers.add(reader);
      }
      for (int i = 0; i < n; i++) {
        db.append(i, 100L + i, hash(i), header(i), body(i));
      }
      appending.set(false);
      for (Thread reader : readers) {
        reader.join();
      }
      assertNull(failure.get(), () -> "a concurrent reader observed corruption: " + failure.get());
      assertEquals(n, db.size());
      for (int i = 0; i < n; i++) {
        assertArrayEquals(body(i), db.get(hash(i)).orElseThrow().body());
      }
    }
  }

  @Test
  void ignoresATruncatedTailRecord(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    try (ImmutableDb db = new ImmutableDb(store)) {
      db.append(0, 100, hash(0), header(0), body(0));
      db.append(1, 200, hash(1), header(1), body(1));
    }
    // Simulate a crash mid-append: chop the active segment file mid-way through the last record,
    // and drop the index sidecar (a crash before close leaves none) so the reopen scans.
    java.nio.file.Files.delete(store.resolve("index"));
    Path seg0 = store.resolve("seg-00000000.dat");
    long full = java.nio.file.Files.size(seg0);
    try (var ch =
        java.nio.channels.FileChannel.open(seg0, java.nio.file.StandardOpenOption.WRITE)) {
      ch.truncate(full - 2);
    }
    try (ImmutableDb db = new ImmutableDb(store)) {
      assertEquals(1, db.size(), "the half-written tail record is dropped");
      assertEquals(0, db.tip().orElseThrow().blockNo());
      assertFalse(db.get(hash(1)).isPresent());
      assertEquals(1, db.recoveryScanCountForTest(), "tail recovery scans one bounded segment");
    }
  }

  @Test
  void writableRecoveryRejectsAMissingMiddleSegment(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    try (ImmutableDb db = perBlockSegments(store)) {
      db.append(0, 100, hash(0), header(0), body(0));
      db.append(1, 200, hash(1), header(1), body(1));
      db.append(2, 300, hash(2), header(2), body(2));
    }
    Files.delete(store.resolve("index"));
    Files.delete(store.resolve("seg-00000001.dat"));

    assertThrows(StorageException.class, () -> perBlockSegments(store));
  }

  @Test
  void writableRecoveryRejectsCorruptionInASealedSegment(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    try (ImmutableDb db = perBlockSegments(store)) {
      db.append(0, 100, hash(0), header(0), body(0));
      db.append(1, 200, hash(1), header(1), body(1));
    }
    Files.delete(store.resolve("index"));
    Path sealed = store.resolve("seg-00000000.dat");
    try (var channel =
        java.nio.channels.FileChannel.open(sealed, java.nio.file.StandardOpenOption.WRITE)) {
      channel.truncate(Files.size(sealed) - 1);
    }

    assertThrows(StorageException.class, () -> perBlockSegments(store));
  }

  @Test
  void writableRecoveryRejectsANon32ByteHashInASealedSegment(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    // The append door refuses non-32-byte hashes, so the malformed record is staged at the byte
    // level: prefix(blockNo, slotNo, hashLen) + hash + prefix(headerLen) + header +
    // prefix(bodyLen) + body.
    Files.createDirectories(store);
    ByteBuffer record = ByteBuffer.allocate(20 + 1 + 4 + 1 + 4 + 3);
    record.putLong(0).putLong(100).putInt(1).put((byte) 1);
    record.putInt(1).put(header(0));
    record.putInt(3).put(body(0));
    Files.write(store.resolve("seg-00000000.dat"), record.array());
    writeSegment(store, 1, 1, 200, hash(1));

    assertThrows(StorageException.class, () -> perBlockSegments(store));
  }

  @Test
  void writableRecoveryAcceptsExactIdentityInEveryCompleteSegment(@TempDir Path dir)
      throws Exception {
    Path store = dir.resolve("immutable");
    writeSegment(store, 0, 0, 100, hash(0));
    writeSegment(store, 1, 1, 200, hash(1));

    try (ImmutableDb recovered = perBlockSegments(store)) {
      assertEquals(2, recovered.size());
      assertArrayEquals(hash(0), recovered.next(null).orElseThrow().hash());
      assertArrayEquals(hash(1), recovered.tip().orElseThrow().hash());
    }
  }

  @Test
  void writableRecoveryAcceptsAContiguousPrunedSuffix(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    try (ImmutableDb db = perBlockSegments(store)) {
      db.append(0, 100, hash(0), header(0), body(0));
      db.append(1, 200, hash(1), header(1), body(1));
      db.append(2, 300, hash(2), header(2), body(2));
    }
    Files.delete(store.resolve("index"));
    Files.delete(store.resolve("seg-00000000.dat"));

    try (ImmutableDb recovered = perBlockSegments(store)) {
      assertEquals(2, recovered.size());
      assertEquals(1, recovered.next(null).orElseThrow().blockNo());
      assertEquals(2, recovered.tip().orElseThrow().blockNo());
    }
  }

  @Test
  void readOnlyOpenRejectsATruncatedTailThatWritableRecoveryDrops(@TempDir Path dir)
      throws Exception {
    Path store = dir.resolve("immutable");
    try (ImmutableDb db = new ImmutableDb(store)) {
      db.append(0, 100, hash(0), header(0), body(0));
      db.append(1, 200, hash(1), header(1), body(1));
    }
    Files.delete(store.resolve("index"));
    Path segment = store.resolve("seg-00000000.dat");
    try (var channel =
        java.nio.channels.FileChannel.open(segment, java.nio.file.StandardOpenOption.WRITE)) {
      channel.truncate(Files.size(segment) - 2);
    }

    assertThrows(
        StorageException.class,
        () -> {
          try (ImmutableDb ignored = ImmutableDb.openReadOnly(store, 10)) {
            // diagnostics must not silently rewrite history by dropping a corrupt tail
          }
        });

    try (ImmutableDb recovered = new ImmutableDb(store)) {
      assertEquals(1, recovered.size(), "the writable crash-recovery path still drops the tail");
    }
  }

  @Test
  void readOnlyOpenRejectsForeignEmptyRootsButAcceptsValidEmptyMetadata(@TempDir Path dir)
      throws Exception {
    Path foreign = dir.resolve("foreign");
    Files.createDirectories(foreign);
    Files.writeString(foreign.resolve("README"), "not an ImmutableDb");
    assertThrows(
        StorageException.class,
        () -> {
          try (ImmutableDb ignored = ImmutableDb.openReadOnly(foreign, 10)) {
            // an arbitrary directory is not a valid empty settled store
          }
        });

    Path valid = dir.resolve("valid-empty");
    try (ImmutableDb ignored = new ImmutableDb(valid)) {
      // close persists the provider's valid empty index metadata
    }
    try (ImmutableDb opened = ImmutableDb.openReadOnly(valid, 10)) {
      assertEquals(0, opened.size());
      assertTrue(opened.tip().isEmpty());
    }
  }

  @Test
  void readOnlyOpenRejectsDiscontinuousAndDuplicateChainIdentity(@TempDir Path dir)
      throws Exception {
    Path gap = dir.resolve("gap");
    writeSegment(gap, 0, 0, 100, hash(0));
    writeSegment(gap, 1, 2, 300, hash(2));
    assertThrows(
        StorageException.class,
        () -> {
          try (ImmutableDb ignored = ImmutableDb.openReadOnly(gap, 10)) {}
        });

    Path duplicateNumber = dir.resolve("duplicate-number");
    writeSegment(duplicateNumber, 0, 0, 100, hash(0));
    writeSegment(duplicateNumber, 1, 0, 200, hash(1));
    assertThrows(
        IllegalArgumentException.class,
        () -> {
          try (ImmutableDb ignored = ImmutableDb.openReadOnly(duplicateNumber, 10)) {}
        });

    Path duplicateHash = dir.resolve("duplicate-hash");
    writeSegment(duplicateHash, 0, 0, 100, hash(7));
    writeSegment(duplicateHash, 1, 1, 200, hash(7));
    assertThrows(
        IllegalArgumentException.class,
        () -> {
          try (ImmutableDb ignored = ImmutableDb.openReadOnly(duplicateHash, 10)) {}
        });
  }

  /**
   * The Byron epoch-boundary shape a strict read-only open must accept. bean numbers settled
   * records by dense storage position ({@code ChainStore.nextBlockNo}), so positions stay
   * contiguous across an EBB; only the <em>slot</em> repeats. From the pinned reference, {@code
   * ouroboros-consensus/.../Byron/Ledger/HeaderValidation.hs} {@code minimumNextSlotNo}: the {@code
   * (IsEBB, IsNotEBB)} transition alone may reuse the slot, every other transition demands {@code
   * succ s}.
   */
  @Test
  void readOnlyOpenAcceptsTheByronEpochBoundarySlotRepeat(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("epoch-boundary");
    writeSegmentRecords(
        store,
        0,
        new long[][] {
          {0, 43_199}, // last block of the preceding epoch
          {1, 43_200}, // the EBB — a fresh position, strictly later slot
          {2, 43_200}, // its successor — shares the EBB's slot
          {3, 43_201} // and the chain moves on
        },
        // CN29: the stored bodies say which record is the EBB (arm 0) and which a main block (1).
        new byte[][] {eraBody(1), eraBody(0), eraBody(1), eraBody(1)});

    try (ImmutableDb opened = ImmutableDb.openReadOnly(store, 10)) {
      assertEquals(4, opened.size());
      assertEquals(3, opened.tip().orElseThrow().blockNo());
      assertEquals(43_200, opened.atNumber(1).orElseThrow().slotNo());
      assertEquals(43_200, opened.atNumber(2).orElseThrow().slotNo());
    }
  }

  /**
   * CN69 (-, regression): a corrupt framing byte in a SEALED segment refuses the open with the
   * segment and the operator action named, and leaves every byte on disk untouched (settled data
   * is never shortened automatically).
   */
  @Test
  void aCorruptSealedSegmentRefusesTheOpenAndLeavesTheBytes(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    try (ImmutableDb db = perBlockSegments(store)) {
      for (int i = 0; i < 3; i++) {
        db.append(i, 100 + i, hash(i), header(i), body(i));
      }
    }
    Files.deleteIfExists(store.resolve("index")); // force the full scan
    Path sealed = store.resolve("seg-00000000.dat");
    byte[] bytes = Files.readAllBytes(sealed);
    bytes[16] = 0x7F; // the first record's hash-length field: framing corruption
    Files.write(sealed, bytes);

    StorageException refused =
        assertThrows(
            StorageException.class, () -> new ImmutableDb(store, new SealPolicy(40, 0, 0)).close());
    assertTrue(refused.getMessage().contains("sealed settled segment 0"), refused.getMessage());
    assertTrue(refused.getMessage().contains("Operator action"), refused.getMessage());
    assertArrayEquals(bytes, Files.readAllBytes(sealed), "the refusal does not touch the segment");
  }

  /** CN69 (+): an intact multi-segment store reopens through the scan. */
  @Test
  void anIntactSealedSegmentStoreStillReopensThroughTheScan(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    try (ImmutableDb db = perBlockSegments(store)) {
      for (int i = 0; i < 3; i++) {
        db.append(i, 100 + i, hash(i), header(i), body(i));
      }
    }
    Files.deleteIfExists(store.resolve("index"));
    try (ImmutableDb reopened = new ImmutableDb(store, new SealPolicy(40, 0, 0))) {
      assertEquals(3, reopened.size());
    }
  }

  /** A verifier that links headers: a block's header IS its parent's hash (empty for the first). */
  private static final class LinkingVerifier implements ImmutableDb.SettledContentVerifier {
    @Override
    public boolean verify(ImmutableDb.StoredBlock block) {
      return true;
    }

    @Override
    public boolean linksHeaders() {
      return true;
    }

    @Override
    public byte[] parentHashOf(byte[] header) {
      return header.length == 0 ? null : header;
    }
  }

  private static void writeLinked(Path store, int brokenAt) {
    try (ImmutableDb db = new ImmutableDb(store, new SealPolicy(40, 0, 0))) {
      for (int i = 0; i < 4; i++) {
        byte[] parent = i == 0 ? new byte[0] : i == brokenAt ? hash(99) : hash(i - 1);
        db.append(i, 100 + i, hash(i), parent, body(i));
      }
    }
  }

  /** CN68 (+): a correctly linked chain opens through the scan with a linking verifier. */
  @Test
  void aLinkedChainOpensWithALinkingVerifier(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    writeLinked(store, -1);
    Files.deleteIfExists(store.resolve("index"));
    try (ImmutableDb db = new ImmutableDb(store, new SealPolicy(40, 0, 0), new LinkingVerifier())) {
      assertEquals(4, db.size());
    }
  }

  /** CN68 (-, regression): a record naming a different parent refuses the scanning open. */
  @Test
  void aBrokenParentLinkRefusesTheScanningOpen(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    writeLinked(store, 2);
    Files.deleteIfExists(store.resolve("index"));
    StorageException refused =
        assertThrows(
            StorageException.class,
            () ->
                new ImmutableDb(store, new SealPolicy(40, 0, 0), new LinkingVerifier()).close());
    assertTrue(refused.getMessage().contains("chain linkage broken"), refused.getMessage());
    // Without a linking verifier the open is unchanged (the check is opt-in wiring).
    try (ImmutableDb db = new ImmutableDb(store, new SealPolicy(40, 0, 0))) {
      assertEquals(4, db.size());
    }
  }

  /** CN29 (-, regression): a regular block at the tip's slot is refused by append. */
  @Test
  void appendRefusesARegularBlockAtTheTipsSlot(@TempDir Path dir) {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("immutable"))) {
      db.append(0, 7, hash(0), header(0), eraBody(1));
      assertThrows(StorageException.class, () -> db.append(1, 7, hash(1), header(1), eraBody(1)));
      assertThrows(StorageException.class, () -> db.append(1, 6, hash(1), header(1), eraBody(1)));
      assertEquals(1, db.size(), "the refused appends left no trace");
      db.append(1, 8, hash(1), header(1), eraBody(1)); // a strictly later slot still lands
      assertEquals(2, db.size());
    }
  }

  /** CN29 (+): the EBB then main block pair is admitted by append and survives a reopen. */
  @Test
  void appendAdmitsAnEbbThenAMainBlockAtOneSlotAndReopens(@TempDir Path dir) {
    Path store = dir.resolve("immutable");
    try (ImmutableDb db = new ImmutableDb(store)) {
      db.append(0, 5, hash(0), header(0), eraBody(1));
      db.append(1, 9, hash(1), header(1), eraBody(0)); // the EBB
      db.append(2, 9, hash(2), header(2), eraBody(1)); // its successor shares the slot
      assertThrows(StorageException.class, () -> db.append(3, 9, hash(3), header(3), eraBody(1)));
    }
    try (ImmutableDb reopened = new ImmutableDb(store)) {
      assertEquals(3, reopened.size());
      assertEquals(9, reopened.tip().orElseThrow().slotNo());
    }
  }

  /** CN29 (-, regression): the reopen scan refuses regular+regular at one slot (EBB-blind before). */
  @Test
  void reopenScanRefusesTwoRegularBlocksAtOneSlot(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("regular-pair");
    writeSegmentRecords(
        store,
        0,
        new long[][] {{0, 6}, {1, 7}, {2, 7}},
        new byte[][] {eraBody(1), eraBody(1), eraBody(1)});

    StorageException readOnly =
        assertThrows(StorageException.class, () -> ImmutableDb.openReadOnly(store, 10).close());
    assertTrue(readOnly.getMessage().contains("repeated immutable slot"), readOnly.getMessage());
    StorageException writable =
        assertThrows(StorageException.class, () -> new ImmutableDb(store).close());
    assertTrue(writable.getMessage().contains("repeated immutable slot"), writable.getMessage());
  }

  /**
   * Only <em>one</em> slot may repeat. An EBB's successor is {@code IsNotEBB}, so the transition
   * out of it is {@code minimumNextSlotNo}'s {@code _otherwise -> succ s} — a third record at the
   * same slot is corruption. Without this bound the post-EBB slot relaxation silently accepts an
   * unbounded run of same-slot records, which the contiguous block numbers keep hidden from the
   * duplicate-identity guard in {@code indexLocated}.
   */
  @Test
  void readOnlyOpenRejectsMoreThanTwoConsecutiveBlocksAtOneSlot(@TempDir Path dir)
      throws Exception {
    Path store = dir.resolve("same-slot-run");
    writeSegmentRecords(store, 0, new long[][] {{0, 100}, {1, 100}, {2, 100}});

    StorageException failure =
        assertThrows(
            StorageException.class,
            () -> {
              try (ImmutableDb ignored = ImmutableDb.openReadOnly(store, 10)) {
                // a run of same-slot records is not an epoch boundary
              }
            });
    assertTrue(
        failure.getMessage().contains("repeated immutable slot"),
        () -> "unexpected message: " + failure.getMessage());
  }

  /**
   * The strict scan owns the contiguity invariant it relies on: a repeated position is rejected in
   * scan order, with the same duplicate-number diagnostic {@code indexLocated} raises, instead of
   * being waved through by the block-number rule and caught incidentally downstream.
   */
  @Test
  void readOnlyOpenRejectsARepeatedBlockNumberDuringTheStrictScan(@TempDir Path dir)
      throws Exception {
    Path store = dir.resolve("repeated-number");
    writeSegmentRecords(store, 0, new long[][] {{0, 100}, {0, 200}, {1, 300}});

    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class,
            () -> {
              try (ImmutableDb ignored = ImmutableDb.openReadOnly(store, 10)) {
                // dense storage positions never repeat, EBB or not
              }
            });
    assertTrue(
        failure.getMessage().contains("duplicate immutable block number 0"),
        () -> "unexpected message: " + failure.getMessage());
  }

  @Test
  void emptyHeaderAndBody(@TempDir Path dir) {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("immutable"))) {
      db.append(0, 100, hash(0), new byte[0], new byte[0]);
      assertEquals(1, db.size());
      ImmutableDb.StoredBlock got = db.get(hash(0)).orElseThrow();
      assertEquals(0, got.header().length);
      assertEquals(0, got.body().length);
      assertEquals(0, got.blockNo());
    }
  }

  @Test
  void veryLargeBlockNumber(@TempDir Path dir) {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("immutable"))) {
      db.append(Long.MAX_VALUE - 1, 1, hash(0), header(0), body(0));
      assertEquals(1, db.size());
      assertEquals(Long.MAX_VALUE - 1, db.tip().orElseThrow().blockNo());
      assertArrayEquals(hash(0), db.tip().orElseThrow().hash());
    }
  }

  @Test
  void atNumberOnEmptyStore(@TempDir Path dir) {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("immutable"))) {
      assertTrue(db.atNumber(0).isEmpty());
      assertTrue(db.atNumber(42).isEmpty());
    }
  }

  @Test
  void writableReopenAuditsEverySidecarEntryWithoutRecoveryScan(@TempDir Path dir)
      throws Exception {
    // Writable reopen authenticates sidecar entries against the authoritative segment identity
    // stream without materialising recovery-scan records.
    Path store = dir.resolve("immutable");
    for (int i = 0; i < 5; i++) {
      try (ImmutableDb db = new ImmutableDb(store)) {
        if (i == 0) {
          for (int b = 0; b < 5; b++) {
            db.append(b, 100L * b, hash(b), header(b), body(b));
          }
        }
      }
    }
    assertTrue(Files.exists(store.resolve("index")), "the index sidecar is written on close");
    try (ImmutableDb db = new ImmutableDb(store)) {
      assertEquals(5, db.size());
      assertEquals(0, db.recoveryScanCountForTest(), "valid sidecar avoids the recovery scan");
      assertEquals(
          0,
          db.recoveryRecordInspectionCountForTest(),
          "valid sidecar avoids recovery-record allocations");
      assertEquals(
          5,
          db.sidecarRecordIdentityInspectionCountForTest(),
          "the sequential cursor authenticates every sidecar entry");
      assertEquals(4, db.tip().orElseThrow().blockNo());
      assertArrayEquals(
          body(2), db.get(hash(2)).orElseThrow().body(), "entries resolve via offsets");
      assertEquals(2, db.atNumber(2).orElseThrow().blockNo());
    }
  }

  @Test
  void sameSizeIndexIdentityCorruptionFallsBackToTheSegment(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    try (ImmutableDb db = new ImmutableDb(store)) {
      db.append(0, 100, hash(0), header(0), body(0));
    }
    Path index = store.resolve("index");
    byte[] sidecar = Files.readAllBytes(index);
    java.nio.ByteBuffer encoded = java.nio.ByteBuffer.wrap(sidecar);
    int segmentCount = encoded.getInt(2 * Integer.BYTES);
    int segmentMetadataBytes = Integer.BYTES + 6 * Long.BYTES;
    int firstEntrySlotOffset =
        3 * Integer.BYTES
            + segmentCount * segmentMetadataBytes
            + 3 * Long.BYTES
            + Integer.BYTES
            + Long.BYTES;
    encoded.putLong(firstEntrySlotOffset, 999);
    Files.write(index, sidecar);

    try (ImmutableDb recovered = new ImmutableDb(store)) {
      assertEquals(1, recovered.recoveryScanCountForTest(), "corrupt sidecar falls back to scan");
      assertEquals(
          100, recovered.tip().orElseThrow().slotNo(), "segment identity is authoritative");
      assertEquals(0, recovered.tip().orElseThrow().blockNo());
    }
  }

  @Test
  void sameSizeSegmentIdentityCorruptionRejectsTheSidecarAndRescans(@TempDir Path dir)
      throws Exception {
    Path store = dir.resolve("immutable");
    try (ImmutableDb db = new ImmutableDb(store)) {
      db.append(0, 100, hash(0), header(0), body(0));
    }
    Path segment = store.resolve("seg-00000000.dat");
    long size = Files.size(segment);
    java.nio.file.attribute.FileTime before = Files.getLastModifiedTime(segment);
    try (java.nio.channels.FileChannel channel =
        java.nio.channels.FileChannel.open(segment, StandardOpenOption.WRITE)) {
      java.nio.ByteBuffer replacement =
          java.nio.ByteBuffer.allocate(Long.BYTES).putLong(999).flip();
      long position = Long.BYTES;
      while (replacement.hasRemaining()) {
        position += channel.write(replacement, position);
      }
    }
    Files.setLastModifiedTime(segment, before);
    assertEquals(size, Files.size(segment), "the corrupt replacement keeps the exact byte length");
    assertEquals(
        before, Files.getLastModifiedTime(segment), "the test restores the original mtime");

    try (ImmutableDb recovered = new ImmutableDb(store)) {
      assertEquals(1, recovered.recoveryScanCountForTest(), "segment mismatch falls back to scan");
      assertEquals(999, recovered.tip().orElseThrow().slotNo());
      assertEquals(0, recovered.tip().orElseThrow().blockNo());
    }
  }

  @Test
  void staleSidecarFallsBackToRebuild(@TempDir Path dir) throws Exception {
    // A writable reopen scans the active segment, so an unindexed crash tail stays bounded even
    // when a stale sidecar is present.
    Path store = dir.resolve("immutable");
    try (ImmutableDb db = new ImmutableDb(store)) {
      db.append(0, 100, hash(0), header(0), body(0));
      db.append(1, 200, hash(1), header(1), body(1));
    }
    // Append a half-written/garbage tail to the active segment → its size now exceeds the
    // sidecar's.
    Files.write(
        store.resolve("seg-00000000.dat"),
        new byte[] {1, 2, 3, 4, 5, 6, 7, 8},
        StandardOpenOption.APPEND);
    try (ImmutableDb db = new ImmutableDb(store)) {
      // The sidecar (stale size) is ignored; the scan recovers the 2 complete records, dropping the
      // garbage tail.
      assertEquals(2, db.size(), "rebuilt, not loaded from the stale sidecar");
      assertEquals(1, db.tip().orElseThrow().blockNo());
      assertEquals(1, db.recoveryScanCountForTest(), "crash-tail fallback remains segment-bounded");
    }
  }

  @Test
  void boundedFallbackCountsAttemptedRecordsAndRejectsRepeatedHashesAcrossSegments(
      @TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    writeSegment(store, 0, 0, 100, hash(7));
    writeSegment(store, 1, 1, 200, hash(7));
    writeSegment(store, 2, 2, 300, hash(7));

    assertThrows(
        IllegalArgumentException.class,
        () -> {
          try (ImmutableDb ignored = ImmutableDb.openReadOnly(store, 2)) {
            // A repeated hash must not keep blockCount below the global attempted-record bound.
          }
        });
  }

  @Test
  void fallbackRejectsDuplicateBlockNumbersBeforePublishingEitherIndex(@TempDir Path dir)
      throws Exception {
    Path store = dir.resolve("immutable");
    writeSegment(store, 0, 0, 100, hash(0));
    writeSegment(store, 1, 0, 200, hash(1));

    assertThrows(
        IllegalArgumentException.class,
        () -> {
          try (ImmutableDb ignored = ImmutableDb.openReadOnly(store, 2)) {
            // A block number is a unique chain position even when the hashes differ.
          }
        });
  }

  @Test
  void readOnlyOpenRejectsNoncanonicalSegmentAliasesBeforeOpeningChannels(@TempDir Path dir)
      throws Exception {
    OperatingSystemMXBean osBean = ManagementFactory.getOperatingSystemMXBean();
    assumeTrue(
        osBean instanceof UnixOperatingSystemMXBean,
        "open-fd counting needs a Unix OperatingSystemMXBean");
    UnixOperatingSystemMXBean unix = (UnixOperatingSystemMXBean) osBean;

    Path store = dir.resolve("immutable");
    writeSegment(store, 1, 0, 100, hash(0));
    Path canonical = store.resolve("seg-00000001.dat");
    Files.copy(canonical, store.resolve("seg-01.dat"), StandardCopyOption.REPLACE_EXISTING);
    Files.copy(canonical, store.resolve("seg-1.dat"), StandardCopyOption.REPLACE_EXISTING);

    long before = unix.getOpenFileDescriptorCount();
    assertThrows(
        IllegalArgumentException.class,
        () -> {
          try (ImmutableDb ignored = ImmutableDb.openReadOnly(store, 8)) {
            // Alias rejection must happen while enumerating names, before any Segment is opened.
          }
        });
    assertEquals(
        before,
        unix.getOpenFileDescriptorCount(),
        "rejecting segment aliases must not leak canonical-segment channels");
  }

  // ---- chunked store: segment rollover, migration, prune (ADR-0020 S2/S3) ----------------------

  @Test
  void rollsOverToMultipleSegments(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    try (ImmutableDb db = perBlockSegments(store)) {
      for (int i = 0; i < 5; i++) {
        db.append(i, 100L * i, hash(i), header(i), body(i));
      }
      assertEquals(5, db.size());
      assertEquals(
          3, db.next(hash(2)).orElseThrow().blockNo(), "next() crosses a segment boundary");
      assertArrayEquals(body(4), db.get(hash(4)).orElseThrow().body());
    }
    try (var files = java.nio.file.Files.list(store)) {
      long segs = files.filter(p -> p.getFileName().toString().startsWith("seg-")).count();
      assertTrue(segs >= 2, "the chain spans multiple segment files (was " + segs + ")");
    }
    try (ImmutableDb db = perBlockSegments(store)) { // reopen via the sidecar
      assertEquals(5, db.size());
      assertEquals(4, db.tip().orElseThrow().blockNo());
      assertArrayEquals(body(0), db.get(hash(0)).orElseThrow().body());
    }
  }

  @Test
  void migratesALegacySingleFileStore(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    // Build a legacy single-FILE store at the store path (the record format is identical, so a bare
    // Segment writing to that path produces exactly what the old single-file ImmutableDb wrote).
    try (Segment legacy = new Segment(0, store)) {
      legacy.scan();
      legacy.append(0, 100, hash(0), header(0), body(0));
      legacy.append(1, 200, hash(1), header(1), body(1));
    }
    java.nio.file.Files.writeString(dir.resolve("immutable.idx"), "stale legacy sidecar");
    assertTrue(java.nio.file.Files.isRegularFile(store), "precondition: a legacy single file");

    try (ImmutableDb db = new ImmutableDb(store)) {
      assertEquals(2, db.size(), "the legacy blocks are read after migration");
      assertEquals(1, db.tip().orElseThrow().blockNo());
      assertArrayEquals(body(1), db.get(hash(1)).orElseThrow().body());
      db.append(2, 300, hash(2), header(2), body(2));
      assertEquals(3, db.size());
    }
    assertTrue(java.nio.file.Files.isDirectory(store), "now a chunked directory");
    assertTrue(
        java.nio.file.Files.exists(store.resolve("seg-00000000.dat")), "legacy adopted as seg 0");
    assertFalse(
        java.nio.file.Files.exists(dir.resolve("immutable.idx")), "stale legacy sidecar dropped");
  }

  @Test
  void firstSlotAndHoldsGenesis(@TempDir Path dir) {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("immutable"))) {
      assertTrue(db.firstSlot().isEmpty());
      assertFalse(db.holdsGenesis());
      db.append(0, 100, hash(0), header(0), body(0));
      assertEquals(OptionalLong.of(100), db.firstSlot());
      assertTrue(db.holdsGenesis(), "rooted at block 0");
    }
    try (ImmutableDb db = new ImmutableDb(dir.resolve("snap"))) {
      db.append(10, 1000, hash(10), header(10), body(10)); // snapshot-bootstrapped above block 0
      assertFalse(db.holdsGenesis());
      assertEquals(OptionalLong.of(1000), db.firstSlot());
    }
  }

  @Test
  void pruneNeverTouchesTheActiveSegment(@TempDir Path dir) {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("immutable"))) { // one (unlimited) segment
      for (int i = 0; i < 4; i++) {
        db.append(i, 100L * i, hash(i), header(i), body(i));
      }
      assertEquals(0, db.pruneBelow(Long.MAX_VALUE), "the active segment is never pruned");
      assertEquals(4, db.size());
    }
  }

  @Test
  void pruneBelowDropsWholeSegmentsBelowTheHorizon(@TempDir Path dir) {
    try (ImmutableDb db = perBlockSegments(dir.resolve("immutable"))) {
      for (int i = 0; i < 10; i++) {
        db.append(i, 100L * i, hash(i), header(i), body(i)); // slots 0..900, one per segment
      }
      assertEquals(5, db.pruneBelow(450), "blocks with slot < 450 (0..4) are dropped");
      assertEquals(5, db.size());
      assertTrue(db.get(hash(4)).isEmpty(), "slot 400 < 450 ⇒ pruned");
      assertTrue(db.get(hash(5)).isPresent(), "slot 500 ≥ 450 ⇒ kept");
      assertEquals(9, db.tip().orElseThrow().blockNo(), "tip unchanged");
      assertEquals(OptionalLong.of(500), db.firstSlot());
      assertFalse(db.holdsGenesis(), "block 0 pruned");
      assertEquals(5, db.next(null).orElseThrow().blockNo(), "next(origin) is the new first block");
    }
  }

  @Test
  void prunedStoreSurvivesReopen(@TempDir Path dir) {
    Path store = dir.resolve("immutable");
    try (ImmutableDb db = perBlockSegments(store)) {
      for (int i = 0; i < 10; i++) {
        db.append(i, 100L * i, hash(i), header(i), body(i));
      }
      db.pruneBelow(450); // keep 5..9
    }
    try (ImmutableDb db = perBlockSegments(store)) { // reopen via the sidecar (now segment-pruned)
      assertEquals(5, db.size());
      assertTrue(db.get(hash(0)).isEmpty());
      assertTrue(db.get(hash(7)).isPresent());
      assertEquals(9, db.tip().orElseThrow().blockNo());
      assertEquals(OptionalLong.of(500), db.firstSlot());
    }
  }

  @Test
  void survivesACrashMidPrune(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    try (ImmutableDb db = perBlockSegments(store)) {
      for (int i = 0; i < 10; i++) {
        db.append(i, 100L * i, hash(i), header(i), body(i));
      }
    }
    // A crash partway through a prune leaves some segments unlinked, some not, and a stale sidecar
    // —
    // unlink the two oldest segs by hand. The surviving files must reopen to a consistent suffix.
    java.nio.file.Files.delete(store.resolve("seg-00000000.dat"));
    java.nio.file.Files.delete(store.resolve("seg-00000001.dat"));
    try (ImmutableDb db = perBlockSegments(store)) {
      assertEquals(8, db.size(), "the surviving segments form a consistent suffix");
      assertTrue(db.get(hash(0)).isEmpty());
      assertTrue(db.get(hash(2)).isPresent());
      assertEquals(9, db.tip().orElseThrow().blockNo());
      assertEquals(2, db.next(null).orElseThrow().blockNo());
    }
  }

  @Test
  void prunesWhileBatchAppendingUnfsynced(@TempDir Path dir) {
    // The from-genesis sync pattern: append a batch with fsync=false, sync once, and prune behind
    // the advancing frontier — the tip (active segment) is always retained.
    Path store = dir.resolve("immutable");
    try (ImmutableDb db = perBlockSegments(store)) {
      for (int i = 0; i < 10; i++) {
        db.append(i, 100L * i, hash(i), header(i), body(i), false);
      }
      db.sync();
      assertEquals(5, db.pruneBelow(450), "prune behind the frontier");
      assertEquals(5, db.size());
      assertTrue(db.get(hash(0)).isEmpty());
      assertTrue(db.get(hash(9)).isPresent(), "the tip is retained");
    }
    try (ImmutableDb db = perBlockSegments(store)) {
      assertEquals(5, db.size(), "reopens to the pruned suffix");
      assertEquals(9, db.tip().orElseThrow().blockNo());
    }
  }

  @Test
  void servesConcurrentReadsWhilePruning(@TempDir Path dir) throws Exception {
    int n = 300; // > 256 ⇒ exercises multi-byte hashes
    try (ImmutableDb db = perBlockSegments(dir.resolve("immutable"))) {
      for (int i = 0; i < n; i++) {
        db.append(i, 100L * i, hash(i), header(i), body(i));
      }
      AtomicReference<Throwable> failure = new AtomicReference<>();
      AtomicBoolean pruning = new AtomicBoolean(true);
      List<Thread> readers = new ArrayList<>();
      for (int r = 0; r < 4; r++) {
        Thread reader =
            new Thread(
                () -> {
                  try {
                    while (pruning.get()) {
                      int b = (int) (Math.random() * n);
                      db.get(hash(b))
                          .ifPresent(
                              sb ->
                                  assertArrayEquals(
                                      body((int) sb.blockNo()),
                                      sb.body(),
                                      "a block read concurrently with a prune must be intact"));
                    }
                  } catch (Throwable e) {
                    failure.set(e);
                  }
                });
        reader.start();
        readers.add(reader);
      }
      for (long h = 0; h <= 100L * n; h += 2_000) {
        db.pruneBelow(h);
      }
      pruning.set(false);
      for (Thread reader : readers) {
        reader.join();
      }
      assertNull(failure.get(), () -> "a concurrent reader failed: " + failure.get());
      assertEquals(n - 1, db.tip().orElseThrow().blockNo(), "the tip is never pruned");
    }
  }

  // ---- symlink hardening (STORE-01) -------------------------------------------------------------
  // The read-only open has always required the `index` sidecar to be a regular non-symlink file;
  // the WRITABLE open followed a link there. The sidecar is store-owned (writeIndex publishes it by
  // atomic rename) and the fast open TRUSTS it to skip the authoritative segment scan, so both
  // postures must refuse a link — a writable open that follows one reads its chain index from
  // wherever the link points.

  @Test
  void aSymlinkedIndexSidecarIsRefusedByTheWritableOpenToo(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    try (ImmutableDb db = new ImmutableDb(store)) {
      db.append(0, 100, hash(0), header(0), body(0));
      db.append(1, 200, hash(1), header(1), body(1));
    }
    Path index = store.resolve("index");
    Path elsewhere = dir.resolve("elsewhere-index");
    Files.move(index, elsewhere);
    try {
      Files.createSymbolicLink(index, elsewhere);
    } catch (UnsupportedOperationException | java.io.IOException unsupported) {
      org.junit.jupiter.api.Assumptions.abort("this filesystem cannot create symbolic links");
      return;
    }
    assertThrows(
        IllegalArgumentException.class,
        () -> new ImmutableDb(store),
        "a writable open must refuse a symlinked index sidecar, as the read-only open already"
            + " does");
    assertThrows(
        IllegalArgumentException.class,
        () -> ImmutableDb.openReadOnly(store, 10),
        "the read-only open refuses it too (unchanged)");
  }

  @Test
  void aRegularIndexSidecarStillTakesTheFastOpen(@TempDir Path dir) {
    Path store = dir.resolve("immutable");
    try (ImmutableDb db = new ImmutableDb(store)) {
      db.append(0, 100, hash(0), header(0), body(0));
      db.append(1, 200, hash(1), header(1), body(1));
    }
    try (ImmutableDb reopened = new ImmutableDb(store)) {
      assertEquals(2, reopened.size());
      assertEquals(
          0,
          reopened.recoveryScanCountForTest(),
          "a regular sidecar is still loaded, not rescanned");
    }
  }

  @Test
  void pruneBelowPreservesYoungerBlockByHashWhenOlderPrunedSegmentSharedItsHash(@TempDir Path dir) {
    Path store = dir.resolve("immutable");
    byte[] dupHash = hash(42);
    try (ImmutableDb db = perBlockSegments(store)) {
      db.append(0, 100, dupHash, header(0), body(0));
      db.append(1, 200, dupHash, header(1), body(1));
      db.append(2, 300, hash(2), header(2), body(2));
      assertEquals(1L, db.pruneBelow(200));
      assertTrue(
          db.contains(dupHash),
          "pruning the older segment must not unlink the younger retained block's byHash entry");
      assertEquals(1L, db.get(dupHash).orElseThrow().blockNo());
    }
  }
}
