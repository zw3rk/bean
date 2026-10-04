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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link FileImmutableDigestCache} — the real {@code cdb-digests.bin}/{@code cdb-digests.bin.crc}
 * implementation of {@link ImmutableDigestCache} (plan §5 S1 MW5, H2). Pins the on-disk round trip,
 * the sequential-append gate, {@link ImmutableDigestCache#merkleRoot} against an independently
 * computed MMR, persistence across a close/reopen, and the fail-closed integrity behaviour the
 * class javadoc documents for a corrupted/partial on-disk state. The real-mainnet-data root gate
 * (plan §5 MW5 "CDB root == published for beacon (659, 9233)") is in {@link
 * FileImmutableDigestCacheMainnetRealDataTest}.
 */
final class FileImmutableDigestCacheTest {

  private static final int MAGIC = 764824073; // mainnet, per ImmutableDigestCacheFormatTest

  /**
   * {@code byte[]} has reference equality, so {@code assertEquals(Optional.of(byte[]), ...)} would
   * compare array identity, not content — compare via hex instead.
   */
  private static void assertDigestEquals(byte[] expected, Optional<byte[]> actual) {
    assertTrue(actual.isPresent(), "expected a present digest");
    assertEquals(
        java.util.HexFormat.of().formatHex(expected),
        java.util.HexFormat.of().formatHex(actual.get()));
  }

  private static ImmutableDigestCache.Trio trio(int seed) {
    byte[] c = new byte[32];
    byte[] p = new byte[32];
    byte[] s = new byte[32];
    java.util.Arrays.fill(c, (byte) seed);
    java.util.Arrays.fill(p, (byte) (seed + 1));
    java.util.Arrays.fill(s, (byte) (seed + 2));
    return new ImmutableDigestCache.Trio(c, p, s);
  }

  @Test
  void freshCacheIsEmpty(@TempDir Path dir) throws IOException {
    try (FileImmutableDigestCache cache = FileImmutableDigestCache.open(dir, MAGIC)) {
      assertEquals(0L, cache.contiguousFrom0());
      assertEquals(Optional.empty(), cache.digest(0, ImmutableDigestCache.DigestKind.CHUNK));
    }
  }

  @Test
  void appendAdvancesContiguousFrom0AndDigestReadsBack(@TempDir Path dir) throws IOException {
    try (FileImmutableDigestCache cache = FileImmutableDigestCache.open(dir, MAGIC)) {
      ImmutableDigestCache.Trio t0 = trio(1);
      cache.append(0, t0);
      assertEquals(1L, cache.contiguousFrom0());
      assertDigestEquals(t0.chunk(), cache.digest(0, ImmutableDigestCache.DigestKind.CHUNK));
      assertDigestEquals(t0.primary(), cache.digest(0, ImmutableDigestCache.DigestKind.PRIMARY));
      assertDigestEquals(
          t0.secondary(), cache.digest(0, ImmutableDigestCache.DigestKind.SECONDARY));

      ImmutableDigestCache.Trio t1 = trio(10);
      cache.append(1, t1);
      assertEquals(2L, cache.contiguousFrom0());
      assertDigestEquals(t1.chunk(), cache.digest(1, ImmutableDigestCache.DigestKind.CHUNK));
    }
  }

  @Test
  void digestOfAnUncachedFileIsEmpty(@TempDir Path dir) throws IOException {
    try (FileImmutableDigestCache cache = FileImmutableDigestCache.open(dir, MAGIC)) {
      cache.append(0, trio(1));
      assertEquals(Optional.empty(), cache.digest(1, ImmutableDigestCache.DigestKind.CHUNK));
      assertEquals(Optional.empty(), cache.digest(-1, ImmutableDigestCache.DigestKind.CHUNK));
    }
  }

  @Test
  void appendRejectsOutOfOrderChunkNo(@TempDir Path dir) throws IOException {
    try (FileImmutableDigestCache cache = FileImmutableDigestCache.open(dir, MAGIC)) {
      cache.append(0, trio(1));
      assertThrows(IllegalArgumentException.class, () -> cache.append(2, trio(2)));
      assertThrows(IllegalArgumentException.class, () -> cache.append(0, trio(3)));
    }
  }

  @Test
  void merkleRootRejectsAnUpToAtOrBeyondContiguousFrom0(@TempDir Path dir) throws IOException {
    try (FileImmutableDigestCache cache = FileImmutableDigestCache.open(dir, MAGIC)) {
      cache.append(0, trio(1));
      assertThrows(IllegalArgumentException.class, () -> cache.merkleRoot(1));
      assertThrows(IllegalArgumentException.class, () -> cache.merkleRoot(-1));
    }
  }

  @Test
  void merkleRootMatchesAnIndependentMmrOverTheSameLeaves(@TempDir Path dir) throws IOException {
    try (FileImmutableDigestCache cache = FileImmutableDigestCache.open(dir, MAGIC)) {
      ImmutableDigestCache.Trio t0 = trio(1);
      ImmutableDigestCache.Trio t1 = trio(10);
      ImmutableDigestCache.Trio t2 = trio(20);
      cache.append(0, t0);
      cache.append(1, t1);
      cache.append(2, t2);

      List<byte[]> leaves = new ArrayList<>();
      leaves.addAll(t0.leaves());
      leaves.addAll(t1.leaves());
      leaves.addAll(t2.leaves());
      byte[] expected = MithrilMmr.computeRoot(leaves);

      assertArrayEquals(expected, cache.merkleRoot(2));
    }
  }

  @Test
  void stateSurvivesACleanCloseAndReopen(@TempDir Path dir) throws IOException {
    try (FileImmutableDigestCache cache = FileImmutableDigestCache.open(dir, MAGIC)) {
      cache.append(0, trio(1));
      cache.append(1, trio(10));
    }
    try (FileImmutableDigestCache reopened = FileImmutableDigestCache.open(dir, MAGIC)) {
      assertEquals(2L, reopened.contiguousFrom0());
      assertDigestEquals(
          trio(10).chunk(), reopened.digest(1, ImmutableDigestCache.DigestKind.CHUNK));
      // A reopened cache must accept the next sequential append exactly as a live one would.
      reopened.append(2, trio(20));
      assertEquals(3L, reopened.contiguousFrom0());
    }
  }

  @Test
  void reopenWithAMismatchedNetworkMagicFails(@TempDir Path dir) throws IOException {
    try (FileImmutableDigestCache cache = FileImmutableDigestCache.open(dir, MAGIC)) {
      cache.append(0, trio(1));
    }
    assertThrows(IOException.class, () -> FileImmutableDigestCache.open(dir, MAGIC + 1));
  }

  @Test
  void aBitFlipInAnAlreadyCommittedRecordIsDetectedAndOpenRefusesWithoutRewriting(@TempDir Path dir)
      throws IOException {
    try (FileImmutableDigestCache cache = FileImmutableDigestCache.open(dir, MAGIC)) {
      cache.append(0, trio(1));
      cache.append(1, trio(10));
    }
    // Flip one bit inside file 0's already-committed trio record, bypassing the cache's own write
    // path entirely (simulates silent on-disk corruption, not a torn write).
    Path bin = dir.resolve("cdb-digests.bin");
    try (RandomAccessFile raf = new RandomAccessFile(bin.toFile(), "rw")) {
      long offset = ImmutableDigestCache.HEADER_SIZE; // first byte of file 0's trio
      raf.seek(offset);
      int b = raf.read();
      raf.seek(offset);
      raf.write(b ^ 0x01);
    }
    byte[] before = Files.readAllBytes(bin);
    // Contract (ImmutableDigestCache class javadoc, plan 8.4): refuse, never self-heal. A
    // snapshot-booted node cannot rebuild a backfilled prefix, so open() must not delete it.
    assertThrows(IOException.class, () -> FileImmutableDigestCache.open(dir, MAGIC));
    assertArrayEquals(before, Files.readAllBytes(bin), "a refused open must not rewrite the file");
  }

  @Test
  void aTornWriteAtTheTailIsIgnoredWithAWarningAndThePriorPrefixIsKept(@TempDir Path dir)
      throws IOException {
    try (FileImmutableDigestCache cache = FileImmutableDigestCache.open(dir, MAGIC)) {
      cache.append(0, trio(1));
      cache.append(1, trio(10));
    }
    // Simulate a crash mid-write of a third record: a few extra, partial bytes appended past the
    // last committed record, with neither the header count nor the sidecar updated. That is
    // within the one-trio uncommitted-tail rule: logged at WARNING, never read, overwritten.
    Path bin = dir.resolve("cdb-digests.bin");
    try (RandomAccessFile raf = new RandomAccessFile(bin.toFile(), "rw")) {
      raf.seek(raf.length());
      raf.write(new byte[] {1, 2, 3}); // a torn, sub-record-sized tail
    }
    java.io.ByteArrayOutputStream err = new java.io.ByteArrayOutputStream();
    java.io.PrintStream savedErr = System.err;
    FileImmutableDigestCache reopened;
    try {
      System.setErr(new java.io.PrintStream(err, true));
      reopened = FileImmutableDigestCache.open(dir, MAGIC);
    } finally {
      System.setErr(savedErr);
    }
    try (reopened) {
      assertTrue(err.toString().contains("uncommitted"), "expected a WARNING:\n" + err);
      assertEquals(2L, reopened.contiguousFrom0());
      assertTrue(
          reopened.digest(0, ImmutableDigestCache.DigestKind.CHUNK).isPresent(),
          "the two prior, committed records must survive a torn trailing write");
      reopened.append(2, trio(20)); // overwrites the torn bytes with a real record
      assertEquals(3L, reopened.contiguousFrom0());
    }
  }

  @Test
  void aZeroByteFileFromACrashBetweenCreateAndTheFirstHeaderWriteIsTreatedAsFresh(@TempDir Path dir)
      throws IOException {
    // Round-2 review finding (Low): FileChannel.open(..., CREATE, ...) can leave a 0-byte
    // cdb-digests.bin if the process crashes before writeHeader's first write ever lands. `fresh`
    // is decided purely by Files.exists(binPath), so a later open() sees an EXISTING-but-empty
    // file, tries to read a full header from it, and fails forever with "unexpected EOF" until
    // someone deletes the file by hand — contrary to this class's crash-safety claim.
    Path bin = dir.resolve("cdb-digests.bin");
    Files.createFile(bin);
    assertEquals(
        0L, Files.size(bin), "precondition: a genuinely empty file, as a crashed create leaves");

    try (FileImmutableDigestCache cache = FileImmutableDigestCache.open(dir, MAGIC)) {
      assertEquals(
          0L, cache.contiguousFrom0(), "a 0-byte file must open exactly like no file at all");
      cache.append(0, trio(1));
      assertEquals(1L, cache.contiguousFrom0());
    }
  }
}
