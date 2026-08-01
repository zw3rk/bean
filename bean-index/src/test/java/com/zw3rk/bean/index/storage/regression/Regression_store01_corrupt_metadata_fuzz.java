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
package com.zw3rk.bean.index.storage.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.storage.SortedRun;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.StorageException;
import com.zw3rk.bean.storage.UtxoRun;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (STORE-01 / LOWLVL storage read-path hardening, 2026-07-15 review): the LSM storage
 * formats trusted local on-disk metadata too far. A corrupt or hostile {@code MANIFEST}, run index,
 * data or bloom file could drive a startup {@link OutOfMemoryError}, a raw
 * Foreign-Function-and-Memory out-of-bounds exception, or a {@code ../} path escape out of the
 * store directory — none of which is a clean, bounded failure.
 *
 * <p>Concretely, before the fix:
 *
 * <ul>
 *   <li>{@code Manifest.read} allocated {@code new ArrayList<>(count)} from an unbounded signed
 *       {@code count}, accepted arbitrary run names (so {@code ../evil} escaped via {@link
 *       UtxoRun#open}/deletion), and ignored trailing bytes.
 *   <li>{@link UtxoRun#open} computed {@code HEADER + count*RECORD} without checked arithmetic (a
 *       negative/overflowing count wrapped the size check), and {@code valueAt} trusted the
 *       disk-derived length/offset before allocating and copying.
 *   <li>{@link SortedRun} trusted index offsets and key/value lengths before allocation/access.
 *   <li>{@link BloomFilter#open} did not establish a positive/aligned {@code mBits}, a sane hash
 *       count or a checked expected size, so a query could divide by zero or slice out of bounds.
 * </ul>
 *
 * <p>The fix bounds-checks every disk-derived length/offset (with {@code Math.*Exact} where a total
 * could overflow) against the mapped/file size <i>before</i> allocation or access, validates every
 * manifest run name as a plain basename resolving under the store root, and rejects implausible
 * header values — turning each hostile input into a bounded {@link StorageException} (or {@link
 * IllegalArgumentException}) while a well-formed store still opens and round-trips byte-for-byte.
 */
final class Regression_store01_corrupt_metadata_fuzz {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  // On-disk magics/geometry, transcribed from the format classes (their constants are private).
  private static final int MANIFEST_MAGIC = 0x424D414E; // "BMAN"
  private static final int RUN_MAGIC = 0x4252554E; // "BRUN"
  private static final int RUN_HEADER = 16; // magic(4) ‖ version(4) ‖ count(8)
  private static final int RUN_KEY = 40; // txId(32) ‖ ix(8 BE)
  private static final int SORTED_MAGIC = 0x5352554E; // "SRUN"
  private static final int BLOOM_MAGIC = 0x42424C4D; // "BBLM"

  // ---------------------------------------------------------------- helpers

  private static byte[] txId(int n) {
    byte[] id = new byte[32];
    id[0] = (byte) (n >>> 8);
    id[31] = (byte) n;
    return id;
  }

  private static byte[] beLong(long v) {
    return ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(v).array();
  }

  private static byte[] beInt(int v) {
    return ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(v).array();
  }

  /** Overwrite {@code bytes} at {@code offset} in {@code file} (a run/index file, post-close). */
  private static void patch(Path file, long offset, byte[] bytes) throws IOException {
    try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
      ch.write(ByteBuffer.wrap(bytes), offset);
    }
  }

  /**
   * A well-formed MANIFEST carrying the given run names (level 0, zero slots/counts) — used to
   * inject a hostile name into the real {@link LsmUtxoStore#open} path.
   */
  private static byte[] manifestBytes(String... names) throws IOException {
    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    try (DataOutputStream out = new DataOutputStream(bos)) {
      out.writeInt(MANIFEST_MAGIC);
      out.writeInt(1); // version
      out.writeLong(names.length + 1L); // nextRunSeq
      out.writeLong(-1L); // highestFlushedSlot
      out.writeInt(names.length);
      for (String name : names) {
        out.writeInt(0); // level
        out.writeLong(0); // minSlot
        out.writeLong(0); // maxSlot
        out.writeLong(0); // entryCount
        byte[] n = name.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        out.writeShort(n.length);
        out.write(n);
      }
    }
    return bos.toByteArray();
  }

  private static void writeManifest(Path dir, byte[] bytes) throws IOException {
    Files.write(dir.resolve("MANIFEST"), bytes);
  }

  /** A 28-byte bloom header with the given fields (no bit array). */
  private static byte[] bloomHeader(long mBits, int kHashes, long expectedCount) {
    ByteBuffer buf = ByteBuffer.allocate(28).order(ByteOrder.BIG_ENDIAN);
    buf.putInt(BLOOM_MAGIC);
    buf.putInt(1); // version
    buf.putLong(mBits);
    buf.putInt(kHashes);
    buf.putLong(expectedCount);
    return buf.array();
  }

  // -------------------------------------------------------------- Manifest

  @Test
  void manifestRejectsPathTraversalRunName(@TempDir Path dir) throws Exception {
    writeManifest(dir, manifestBytes("../evil"));
    assertThrows(StorageException.class, () -> LsmUtxoStore.open(dir, BPK));
    // The traversal target must never be touched outside the store dir.
    assertFalse(Files.exists(dir.getParent().resolve("evil.idx")), "no escape open");
  }

  @Test
  void manifestRejectsAbsoluteAndSeparatorRunNames(@TempDir Path dir) throws Exception {
    writeManifest(dir, manifestBytes("sub/run-00000000"));
    assertThrows(StorageException.class, () -> LsmUtxoStore.open(dir, BPK));
  }

  @Test
  void manifestRejectsImplausibleEntryCount(@TempDir Path dir) throws Exception {
    // Header claims 1000 entries but the file has no entry bytes — a hostile count that would have
    // driven `new ArrayList<>(1000)`/OOM at scale.
    byte[] header = manifestBytes(); // valid empty header (28 bytes)
    ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN).putInt(24, 1000); // overwrite count field
    writeManifest(dir, header);
    assertThrows(StorageException.class, () -> LsmUtxoStore.open(dir, BPK));
  }

  @Test
  void manifestRejectsTrailingBytes(@TempDir Path dir) throws Exception {
    byte[] header = manifestBytes(); // 28 bytes, count 0
    byte[] withGarbage = new byte[header.length + 1];
    System.arraycopy(header, 0, withGarbage, 0, header.length);
    withGarbage[header.length] = 0x7F; // one trailing byte
    writeManifest(dir, withGarbage);
    assertThrows(StorageException.class, () -> LsmUtxoStore.open(dir, BPK));
  }

  @Test
  void manifestRejectsTruncatedEntry(@TempDir Path dir) throws Exception {
    // count 1, a full fixed entry header claiming a 200-byte name, but only 10 name bytes present.
    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    try (DataOutputStream out = new DataOutputStream(bos)) {
      out.writeInt(MANIFEST_MAGIC);
      out.writeInt(1);
      out.writeLong(2L);
      out.writeLong(-1L);
      out.writeInt(1); // count
      out.writeInt(0); // level
      out.writeLong(0); // minSlot
      out.writeLong(0); // maxSlot
      out.writeLong(0); // entryCount
      out.writeShort(200); // nameLen — but we write only 10 bytes below
      out.write(new byte[10]);
    }
    writeManifest(dir, bos.toByteArray());
    assertThrows(StorageException.class, () -> LsmUtxoStore.open(dir, BPK));
  }

  // --------------------------------------------------------------- UtxoRun

  @Test
  void utxoRunRejectsNegativeCountHeader(@TempDir Path dir) throws Exception {
    // magic ‖ version ‖ count = -1: before the fix the size check `byteSize < HEADER +
    // count*RECORD`
    // saw a negative product and passed, opening a run with a nonsense count.
    byte[] idx = new byte[RUN_HEADER];
    System.arraycopy(beInt(RUN_MAGIC), 0, idx, 0, 4);
    System.arraycopy(beInt(1), 0, idx, 4, 4);
    System.arraycopy(beLong(-1L), 0, idx, 8, 8);
    Files.write(dir.resolve("run-x.idx"), idx);
    assertThrows(StorageException.class, () -> UtxoRun.open(dir, "run-x"));
  }

  @Test
  void utxoRunRejectsOverflowingCountHeader(@TempDir Path dir) throws Exception {
    // count = Long.MAX_VALUE: count*RECORD overflows; checked arithmetic must reject it.
    byte[] idx = new byte[RUN_HEADER];
    System.arraycopy(beInt(RUN_MAGIC), 0, idx, 0, 4);
    System.arraycopy(beInt(1), 0, idx, 4, 4);
    System.arraycopy(beLong(Long.MAX_VALUE), 0, idx, 8, 8);
    Files.write(dir.resolve("run-y.idx"), idx);
    assertThrows(StorageException.class, () -> UtxoRun.open(dir, "run-y"));
  }

  @Test
  void utxoRunRejectsNegativeValueLength(@TempDir Path dir) throws Exception {
    try (UtxoRun run =
        UtxoRun.build(
            dir,
            "run-neg",
            List.of(UtxoRun.Entry.of(txId(1), 0, new byte[] {1, 2, 3, 4})).iterator(),
            BPK)) {
      // no-op; build wrote the files
      assertTrue(run.size() == 1);
    }
    // len field of record 0: RUN_HEADER + RUN_KEY + offset(8). Patch to -2 (not the -1 tombstone).
    patch(dir.resolve("run-neg.idx"), RUN_HEADER + RUN_KEY + 8L, beInt(-2));
    try (UtxoRun run = UtxoRun.open(dir, "run-neg")) {
      assertThrows(StorageException.class, () -> run.get(txId(1), 0));
    }
  }

  @Test
  void utxoRunRejectsOutOfRangeValueOffset(@TempDir Path dir) throws Exception {
    try (UtxoRun run =
        UtxoRun.build(
            dir,
            "run-off",
            List.of(UtxoRun.Entry.of(txId(2), 0, new byte[] {9, 8, 7, 6})).iterator(),
            BPK)) {
      assertTrue(run.size() == 1);
    }
    // offset field of record 0: RUN_HEADER + RUN_KEY. Patch to a value far past the .dat segment.
    patch(dir.resolve("run-off.idx"), RUN_HEADER + (long) RUN_KEY, beLong(1L << 40));
    try (UtxoRun run = UtxoRun.open(dir, "run-off")) {
      assertThrows(StorageException.class, () -> run.get(txId(2), 0));
    }
  }

  // -------------------------------------------------------------- SortedRun

  @Test
  void sortedRunRejectsCorruptKeyLength(@TempDir Path dir) throws Exception {
    try (SortedRun r =
        SortedRun.build(
            dir,
            "s-key",
            List.of(new SortedRun.Entry("addr1".getBytes(), "v1".getBytes())).iterator(),
            1,
            10)) {
      assertTrue(r.size() == 1);
    }
    // First record's keyLen is the first 4 bytes of .sdat. Patch to a length past the data segment.
    patch(dir.resolve("s-key.sdat"), 0, beInt(1_000_000));
    try (SortedRun r = SortedRun.open(dir, "s-key")) {
      assertThrows(com.zw3rk.bean.index.storage.StorageException.class, () -> r.all().next());
    }
  }

  @Test
  void sortedRunRejectsOutOfRangeOffset(@TempDir Path dir) throws Exception {
    try (SortedRun r =
        SortedRun.build(
            dir,
            "s-off",
            List.of(new SortedRun.Entry("addr1".getBytes(), "v1".getBytes())).iterator(),
            1,
            10)) {
      assertTrue(r.size() == 1);
    }
    // offset[0] lives at .sidx byte 8 (after magic ‖ version). Patch to a value past the .sdat.
    patch(dir.resolve("s-off.sidx"), 8, beLong(1L << 40));
    try (SortedRun r = SortedRun.open(dir, "s-off")) {
      assertThrows(com.zw3rk.bean.index.storage.StorageException.class, () -> r.all().next());
    }
  }

  // ------------------------------------------------------------- BloomFilter

  @Test
  void bloomRejectsZeroMBits() {
    assertThrows(
        StorageException.class,
        () -> BloomFilter.open(MemorySegment.ofArray(bloomHeader(0, 1, 0))));
  }

  @Test
  void bloomRejectsNegativeMBits() {
    assertThrows(
        StorageException.class,
        () -> BloomFilter.open(MemorySegment.ofArray(bloomHeader(-8, 1, 0))));
  }

  @Test
  void bloomRejectsUnalignedMBits() {
    // mBits=7 is not a whole number of bytes; the slice/modulo would go out of the bit array.
    assertThrows(
        StorageException.class,
        () -> BloomFilter.open(MemorySegment.ofArray(bloomHeader(7, 1, 0))));
  }

  @Test
  void bloomRejectsInsaneHashCount() {
    byte[] header = bloomHeader(64, 0, 0); // 64 bits => 8-byte bit array; needs body
    byte[] file = new byte[28 + 8];
    System.arraycopy(header, 0, file, 0, 28);
    assertThrows(StorageException.class, () -> BloomFilter.open(MemorySegment.ofArray(file)));
    byte[] neg = new byte[28 + 8];
    System.arraycopy(bloomHeader(64, -1, 0), 0, neg, 0, 28);
    assertThrows(StorageException.class, () -> BloomFilter.open(MemorySegment.ofArray(neg)));
  }

  // ------------------------------------------------------- valid still works

  @Test
  void validArtifactsStillOpenAndRoundTrip(@TempDir Path dir) throws Exception {
    // UtxoRun round-trip (also exercises a valid .bloom via UtxoRun.open).
    Path runDir = dir.resolve("run");
    try (UtxoRun run =
        UtxoRun.build(
            runDir,
            "run-00000000",
            List.of(UtxoRun.Entry.of(txId(0x0A), 3, new byte[] {1, 2, 3})).iterator(),
            BPK)) {
      var look = run.get(txId(0x0A), 3);
      assertArrayEquals(
          new byte[] {1, 2, 3}, ((com.zw3rk.bean.storage.UtxoLookup.Present) look).value());
    }
    try (UtxoRun reopened = UtxoRun.open(runDir, "run-00000000")) {
      assertTrue(reopened.containsValue(txId(0x0A), 3));
    }

    // SortedRun round-trip.
    Path sortDir = dir.resolve("sort");
    try (SortedRun r =
        SortedRun.build(
            sortDir,
            "s",
            List.of(
                    new SortedRun.Entry("addr1".getBytes(), "v1".getBytes()),
                    new SortedRun.Entry("addr2".getBytes(), "v2".getBytes()))
                .iterator(),
            2,
            10)) {
      assertArrayEquals("v2".getBytes(), r.get("addr2".getBytes()).orElseThrow());
    }
    try (SortedRun r = SortedRun.open(sortDir, "s")) {
      assertArrayEquals("v1".getBytes(), r.get("addr1".getBytes()).orElseThrow());
    }

    // BloomFilter round-trip (build → write → reopen over a heap segment).
    BloomFilter bf = BloomFilter.create(100, BPK);
    bf.add(1234L, 5678L);
    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    bf.writeTo(new DataOutputStream(bos));
    BloomFilter reopened = BloomFilter.open(MemorySegment.ofArray(bos.toByteArray()));
    assertTrue(reopened.mightContain(1234L, 5678L), "no false negative for an added key");

    // LsmUtxoStore end-to-end: create, write, close, reopen, read.
    Path lsmDir = dir.resolve("lsm");
    try (LsmUtxoStore store = LsmUtxoStore.create(lsmDir, BPK)) {
      store.put(txId(0x11), 0, new byte[] {5, 5, 5}, 10);
      store.flush(10); // settle everything up to slot 10 into a level-0 run
    }
    try (LsmUtxoStore store = LsmUtxoStore.open(lsmDir, BPK)) {
      assertArrayEquals(new byte[] {5, 5, 5}, store.get(txId(0x11), 0).orElseThrow());
    }
  }
}
