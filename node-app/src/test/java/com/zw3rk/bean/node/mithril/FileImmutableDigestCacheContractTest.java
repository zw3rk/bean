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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The frozen {@link ImmutableDigestCache} open contract (class javadoc, plan section 8 item 4) as
 * implemented by {@link FileImmutableDigestCache}: the {@link
 * ImmutableDigestCache.IntegritySidecar} in {@code cdb-digests.bin.crc}; open REFUSES (throws,
 * rewrites nothing) on every listed condition; an uncommitted tail is logged at WARNING, never
 * read, and overwritten by the next append; and what a crash inside {@code appendAll} leaves
 * behind.
 */
final class FileImmutableDigestCacheContractTest {

  private static final int MAGIC = 764824073;
  private static final int REC = ImmutableDigestCache.CHUNK_RECORD_SIZE;
  private static final int HDR = ImmutableDigestCache.HEADER_SIZE;

  private static ImmutableDigestCache.Trio trio(int seed) {
    byte[] c = new byte[32];
    byte[] p = new byte[32];
    byte[] s = new byte[32];
    java.util.Arrays.fill(c, (byte) seed);
    java.util.Arrays.fill(p, (byte) (seed + 1));
    java.util.Arrays.fill(s, (byte) (seed + 2));
    return new ImmutableDigestCache.Trio(c, p, s);
  }

  private static void seed(Path dir, int n) throws IOException {
    try (FileImmutableDigestCache cache = FileImmutableDigestCache.open(dir, MAGIC)) {
      for (int i = 0; i < n; i++) {
        cache.append(i, trio(i * 3));
      }
    }
  }

  private static Path bin(Path dir) {
    return dir.resolve("cdb-digests.bin");
  }

  private static Path crc(Path dir) {
    return dir.resolve("cdb-digests.bin.crc");
  }

  private static void flipBit(Path file, long offset) throws IOException {
    try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "rw")) {
      raf.seek(offset);
      int b = raf.read();
      raf.seek(offset);
      raf.write(b ^ 0x01);
    }
  }

  /** Opens must throw and leave both files byte-identical (no self-heal, no rewrite). */
  private static void assertRefusedWithoutRewrite(Path dir) throws IOException {
    byte[] binBefore = Files.exists(bin(dir)) ? Files.readAllBytes(bin(dir)) : null;
    byte[] crcBefore = Files.exists(crc(dir)) ? Files.readAllBytes(crc(dir)) : null;
    assertThrows(IOException.class, () -> FileImmutableDigestCache.open(dir, MAGIC));
    if (binBefore == null) {
      assertFalse(Files.exists(bin(dir)));
    } else {
      assertArrayEquals(binBefore, Files.readAllBytes(bin(dir)), "bin was rewritten");
    }
    if (crcBefore == null) {
      assertFalse(Files.exists(crc(dir)));
    } else {
      assertArrayEquals(crcBefore, Files.readAllBytes(crc(dir)), "sidecar was rewritten");
    }
  }

  /** Runs open() capturing System.err (the node logger writes WARNING there). */
  private static FileImmutableDigestCache openCapturing(Path dir, ByteArrayOutputStream err)
      throws IOException {
    PrintStream saved = System.err;
    try {
      System.setErr(new PrintStream(err, true));
      return FileImmutableDigestCache.open(dir, MAGIC);
    } finally {
      System.setErr(saved);
    }
  }

  // ---- format ------------------------------------------------------------------------------

  @Test
  void aFreshCacheWritesTheFrozenSidecarAndNoPrivateCheckpoint(@TempDir Path dir)
      throws IOException {
    seed(dir, 0);
    assertTrue(Files.exists(crc(dir)), "cdb-digests.bin.crc must exist");
    assertFalse(Files.exists(dir.resolve("cdb-digests.ckpt")), "no private checkpoint format");
    ImmutableDigestCache.IntegritySidecar sc =
        ImmutableDigestCache.IntegritySidecar.decode(Files.readAllBytes(crc(dir)));
    assertEquals(0L, sc.contiguousFrom0());
    assertEquals(0, sc.dataRegionCrc32());
  }

  @Test
  void afterAppendsTheSidecarHoldsTheCountAndTheWholeRegionCrc(@TempDir Path dir)
      throws IOException {
    seed(dir, 3);
    byte[] all = Files.readAllBytes(bin(dir));
    CRC32 expected = new CRC32();
    expected.update(all, HDR, 3 * REC);
    ImmutableDigestCache.IntegritySidecar sc =
        ImmutableDigestCache.IntegritySidecar.decode(Files.readAllBytes(crc(dir)));
    assertEquals(3L, sc.contiguousFrom0());
    assertEquals((int) expected.getValue(), sc.dataRegionCrc32());
  }

  // ---- refusals (one test per listed condition) --------------------------------------------

  @Test
  void refusesWhenTheSidecarIsMissingWhileDataExists(@TempDir Path dir) throws IOException {
    seed(dir, 5);
    Files.delete(crc(dir));
    assertRefusedWithoutRewrite(dir);
  }

  @Test
  void refusesWhenTheSidecarFailsItsOwnSelfCrc(@TempDir Path dir) throws IOException {
    seed(dir, 5);
    flipBit(crc(dir), 20); // inside dataRegionCrc32, covered by the trailing self-CRC
    assertRefusedWithoutRewrite(dir);
  }

  @Test
  void refusesWhenTheDataFileHoldsFewerTriosThanTheSidecarCommitted(@TempDir Path dir)
      throws IOException {
    seed(dir, 5);
    try (RandomAccessFile raf = new RandomAccessFile(bin(dir).toFile(), "rw")) {
      raf.setLength(HDR + 3L * REC);
    }
    assertRefusedWithoutRewrite(dir);
  }

  @Test
  void refusesWhenTheCommittedRegionCrcDisagrees(@TempDir Path dir) throws IOException {
    seed(dir, 5);
    flipBit(bin(dir), HDR + 3L * REC + 7); // a bit inside record 3
    assertRefusedWithoutRewrite(dir);
  }

  @Test
  void refusesWhenTheHeaderCountExceedsTheSidecarByMoreThanOne(@TempDir Path dir)
      throws IOException {
    seed(dir, 5);
    try (RandomAccessFile raf = new RandomAccessFile(bin(dir).toFile(), "rw")) {
      raf.seek(0);
      raf.write(new ImmutableDigestCache.Header(MAGIC, 7).encode());
    }
    assertRefusedWithoutRewrite(dir);
  }

  @Test
  void aZeroByteDataFileWithASidecarPresentIsRefusedNotTreatedAsFresh(@TempDir Path dir)
      throws IOException {
    seed(dir, 2);
    try (RandomAccessFile raf = new RandomAccessFile(bin(dir).toFile(), "rw")) {
      raf.setLength(0);
    }
    assertRefusedWithoutRewrite(dir);
  }

  // ---- tolerated: header written, sidecar not yet (crash inside create) ----------------------

  @Test
  void aHeaderOnlyFileWithNoSidecarIsAFreshCache(@TempDir Path dir) throws IOException {
    Files.write(bin(dir), new ImmutableDigestCache.Header(MAGIC, 0).encode());
    try (FileImmutableDigestCache cache = FileImmutableDigestCache.open(dir, MAGIC)) {
      assertEquals(0L, cache.contiguousFrom0());
      cache.append(0, trio(1));
    }
    assertTrue(Files.exists(crc(dir)));
  }

  // ---- uncommitted tail ----------------------------------------------------------------------

  @Test
  void oneUncommittedTrioIsWarnedOnceNeverReadAndOverwrittenByTheNextAppend(@TempDir Path dir)
      throws IOException {
    seed(dir, 5);
    byte[] rootBefore;
    try (FileImmutableDigestCache c = FileImmutableDigestCache.open(dir, MAGIC)) {
      rootBefore = c.merkleRoot(4);
    }
    // Crash after the data write+fsync but before the sidecar: a sixth trio sits on disk and the
    // header may already say 6, while the sidecar still commits 5.
    try (RandomAccessFile raf = new RandomAccessFile(bin(dir).toFile(), "rw")) {
      raf.seek(HDR + 5L * REC);
      raf.write(trio(77).encode());
      raf.seek(0);
      raf.write(new ImmutableDigestCache.Header(MAGIC, 6).encode());
    }
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    try (FileImmutableDigestCache c = openCapturing(dir, err)) {
      assertTrue(err.toString().contains("uncommitted"), "expected a WARNING:\n" + err);
      assertEquals(5L, c.contiguousFrom0(), "the sidecar's committed count is authoritative");
      assertTrue(c.digest(5, ImmutableDigestCache.DigestKind.CHUNK).isEmpty());
      assertThrows(IllegalArgumentException.class, () -> c.merkleRoot(5));
      assertArrayEquals(rootBefore, c.merkleRoot(4));
      c.append(5, trio(88));
      assertArrayEquals(
          trio(88).chunk(), c.digest(5, ImmutableDigestCache.DigestKind.CHUNK).orElseThrow());
    }
    ByteArrayOutputStream err2 = new ByteArrayOutputStream();
    try (FileImmutableDigestCache c = openCapturing(dir, err2)) {
      assertEquals(6L, c.contiguousFrom0());
      assertFalse(err2.toString().contains("uncommitted"), "no warning once overwritten");
    }
  }

  // ---- what a crash inside appendAll leaves behind -----------------------------------------

  @Test
  void aCrashAfterAppendAllWroteDataBeforeTheSidecarLeavesAnIgnoredTail(@TempDir Path dir)
      throws IOException {
    // appendAll writes ALL records, forces, then writes the sidecar, then the header. A crash
    // before the sidecar leaves header and sidecar at n and k >> 1 uncommitted records past it.
    seed(dir, 3);
    try (RandomAccessFile raf = new RandomAccessFile(bin(dir).toFile(), "rw")) {
      raf.seek(HDR + 3L * REC);
      for (int i = 0; i < 40; i++) {
        raf.write(trio(100 + i).encode());
      }
    }
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    try (FileImmutableDigestCache c = openCapturing(dir, err)) {
      assertTrue(err.toString().contains("uncommitted"), "expected a WARNING:\n" + err);
      assertEquals(3L, c.contiguousFrom0(), "the committed prefix is untouched");
      assertTrue(c.digest(3, ImmutableDigestCache.DigestKind.CHUNK).isEmpty());
      c.append(3, trio(9));
    }
    try (FileImmutableDigestCache c = FileImmutableDigestCache.open(dir, MAGIC)) {
      assertEquals(4L, c.contiguousFrom0());
    }
  }

  @Test
  void aCrashAfterTheSidecarBeforeTheHeaderOpensAtTheSidecarCount(@TempDir Path dir)
      throws IOException {
    seed(dir, 3);
    byte[] oldHeader = new byte[HDR];
    try (RandomAccessFile raf = new RandomAccessFile(bin(dir).toFile(), "r")) {
      raf.readFully(oldHeader);
    }
    List<ImmutableDigestCache.Trio> more = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      more.add(trio(50 + i));
    }
    try (FileImmutableDigestCache c = FileImmutableDigestCache.open(dir, MAGIC)) {
      c.appendAll(more);
    }
    try (RandomAccessFile raf = new RandomAccessFile(bin(dir).toFile(), "rw")) {
      raf.seek(0);
      raf.write(oldHeader); // header never reached its new count
    }
    try (FileImmutableDigestCache c = FileImmutableDigestCache.open(dir, MAGIC)) {
      assertEquals(7L, c.contiguousFrom0(), "sidecar + intact region commit all seven");
      assertArrayEquals(
          trio(53).chunk(), c.digest(6, ImmutableDigestCache.DigestKind.CHUNK).orElseThrow());
    }
  }
}
