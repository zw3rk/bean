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
package com.zw3rk.bean.diagnostics.checkpoint;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.Point;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Optional;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * TDD coverage for {@link LedgerCheckpointStore} (#157 WP-B): the atomic bundle store carrying
 * {@code {settledPoint, sigma, governance}}. Positive round-trip, then the fail-safe negative
 * matrix the class Javadoc promises (missing / wrong-magic / truncated / sha256-mismatch all
 * resolve to {@link Optional#empty()}, never an exception), then the atomicity guarantees ({@code
 * write} never exposes a partial file; a stray or unmoved {@code .tmp} never masquerades as the
 * real checkpoint).
 */
final class LedgerCheckpointStoreTest {

  // ---- test fixtures -----------------------------------------------------------------------

  private static Point point(long slot, int hashLen, long seed) {
    byte[] hash = randomBytes(hashLen, seed);
    return Point.at(slot, hash);
  }

  private static byte[] randomBytes(int len, long seed) {
    byte[] b = new byte[len];
    new Random(seed).nextBytes(b);
    return b;
  }

  private static LedgerCheckpoint sampleCheckpoint(long slot, long seed) {
    return new LedgerCheckpoint(
        point(slot, 32, seed), randomBytes(4096, seed + 1), randomBytes(512, seed + 2));
  }

  // ---- positive: round trip ----------------------------------------------------------------

  @Test
  void roundTripsAConsistentBundle(@TempDir Path dir) throws IOException {
    LedgerCheckpoint written = sampleCheckpoint(123_456L, 1L);

    LedgerCheckpointStore.write(dir, written);
    Optional<LedgerCheckpoint> loaded = LedgerCheckpointStore.load(dir);

    assertTrue(loaded.isPresent(), "a freshly-written checkpoint must load");
    assertEquals(written.settledPoint(), loaded.get().settledPoint());
    assertArrayEquals(written.sigma(), loaded.get().sigma());
    assertArrayEquals(written.governance(), loaded.get().governance());
  }

  @Test
  void roundTripsEmptyBlobsAndZeroSlot(@TempDir Path dir) throws IOException {
    // Edge case: zero-length opaque blobs and a zero slot are structurally valid CBOR byte
    // strings / a legitimate point — the store must not special-case emptiness.
    LedgerCheckpoint written = new LedgerCheckpoint(point(0L, 32, 7L), new byte[0], new byte[0]);

    LedgerCheckpointStore.write(dir, written);
    Optional<LedgerCheckpoint> loaded = LedgerCheckpointStore.load(dir);

    assertTrue(loaded.isPresent());
    assertEquals(written.settledPoint(), loaded.get().settledPoint());
    assertArrayEquals(new byte[0], loaded.get().sigma());
    assertArrayEquals(new byte[0], loaded.get().governance());
  }

  @Test
  void aSecondWriteFullyReplacesTheFirst(@TempDir Path dir) throws IOException {
    LedgerCheckpoint first = sampleCheckpoint(10L, 11L);
    LedgerCheckpoint second = sampleCheckpoint(20L, 22L);

    LedgerCheckpointStore.write(dir, first);
    LedgerCheckpointStore.write(dir, second);
    Optional<LedgerCheckpoint> loaded = LedgerCheckpointStore.load(dir);

    assertTrue(loaded.isPresent());
    assertEquals(second.settledPoint(), loaded.get().settledPoint());
    assertArrayEquals(second.sigma(), loaded.get().sigma());
    assertArrayEquals(second.governance(), loaded.get().governance());
  }

  @Test
  void defaultPathIsTheDbDirSiblingFile(@TempDir Path dir) {
    assertEquals(dir.resolve("ledger-checkpoint"), LedgerCheckpointStore.defaultPath(dir));
  }

  @Test
  void writeCreatesMissingParentDirectories(@TempDir Path dir) throws IOException {
    Path nested = dir.resolve("db").resolve("preview");
    assertFalse(Files.exists(nested));

    LedgerCheckpointStore.write(nested, sampleCheckpoint(5L, 3L));

    assertTrue(Files.isRegularFile(LedgerCheckpointStore.defaultPath(nested)));
  }

  // ---- negative / fail-safe: never throw, always Optional.empty() --------------------------

  @Test
  void hc19ASymlinkedCheckpointIsRefusedNotFollowed(@TempDir Path dir) throws IOException {
    // HC19: a valid checkpoint elsewhere, reached through a link at <db>/ledger-checkpoint.
    Path elsewhere = dir.resolve("elsewhere");
    LedgerCheckpointStore.write(elsewhere, sampleCheckpoint(11L, 4L));
    assertTrue(LedgerCheckpointStore.load(elsewhere).isPresent(), "control: the real file loads");
    Path db = Files.createDirectories(dir.resolve("db"));
    Files.createSymbolicLink(
        LedgerCheckpointStore.defaultPath(db), LedgerCheckpointStore.defaultPath(elsewhere));
    assertEquals(Optional.empty(), LedgerCheckpointStore.load(db));
  }

  @Test
  void hc19AFileTooLargeForTheHeapIsAbsentNotAnOutOfMemoryError(@TempDir Path dir)
      throws IOException {
    // HC19: under the 2 GiB array bound but past the test heap (2g by default): allocating its
    // array throws OutOfMemoryError, an Error the IOException-only catch let escape. Sparse.
    Path file = LedgerCheckpointStore.defaultPath(dir);
    try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(file.toFile(), "rw")) {
      raf.setLength(Integer.MAX_VALUE - 16L);
    }
    try {
      org.junit.jupiter.api.Assumptions.assumeTrue(
          Files.size(file) == Integer.MAX_VALUE - 16L, "filesystem cannot make a sparse file");
      org.junit.jupiter.api.Assumptions.assumeTrue(
          Runtime.getRuntime().maxMemory() <= 2L << 30, "a heap past 2 GiB may fit the array");
      assertEquals(Optional.empty(), LedgerCheckpointStore.load(dir));
    } finally {
      Files.deleteIfExists(file);
    }
  }

  @Test
  void missingFileIsAbsent(@TempDir Path dir) {
    // dir exists (JUnit created it) but nothing has ever been written into it.
    Optional<LedgerCheckpoint> loaded = assertDoesNotThrow(() -> LedgerCheckpointStore.load(dir));
    assertTrue(loaded.isEmpty());
  }

  @Test
  void emptyDirIsAbsent(@TempDir Path dir) {
    Path empty = dir.resolve("empty");
    assertDoesNotThrow(() -> Files.createDirectories(empty));
    Optional<LedgerCheckpoint> loaded = assertDoesNotThrow(() -> LedgerCheckpointStore.load(empty));
    assertTrue(loaded.isEmpty());
  }

  @Test
  void nonExistentDirIsAbsent(@TempDir Path dir) {
    Path missing = dir.resolve("never-created");
    Optional<LedgerCheckpoint> loaded =
        assertDoesNotThrow(() -> LedgerCheckpointStore.load(missing));
    assertTrue(loaded.isEmpty());
  }

  @Test
  void wrongMagicWithAnOtherwiseValidChecksumIsRejected(@TempDir Path dir) throws IOException {
    // Constructed directly (not via write()) so the sha256 trailer IS correct for this body —
    // isolating the magic check from the sha256 check (a byte flip would fail both at once).
    CborWriter w = new CborWriter();
    w.writeArrayHeader(6)
        .writeText("not-the-real-magic")
        .writeUInt(1)
        .writeInt(100L)
        .writeBytes(randomBytes(32, 1L))
        .writeBytes(randomBytes(16, 2L))
        .writeBytes(randomBytes(16, 3L));
    writeRawFile(dir, w.toByteArray());

    Optional<LedgerCheckpoint> loaded = assertDoesNotThrow(() -> LedgerCheckpointStore.load(dir));
    assertTrue(loaded.isEmpty(), "a wrong magic (even with a matching checksum) must be rejected");
  }

  @Test
  void unsupportedVersionIsRejected(@TempDir Path dir) throws IOException {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(6)
        .writeText("bean-ledger-checkpoint")
        .writeUInt(99) // not FORMAT_VERSION
        .writeInt(100L)
        .writeBytes(randomBytes(32, 1L))
        .writeBytes(randomBytes(16, 2L))
        .writeBytes(randomBytes(16, 3L));
    writeRawFile(dir, w.toByteArray());

    Optional<LedgerCheckpoint> loaded = assertDoesNotThrow(() -> LedgerCheckpointStore.load(dir));
    assertTrue(loaded.isEmpty());
  }

  @Test
  void structurallyMalformedBodyWithAMatchingChecksumIsStillRejected(@TempDir Path dir)
      throws IOException {
    // Defense in depth: even when the sha256 trailer is computed over (and therefore matches) a
    // deliberately-malformed body — wrong arity, so the CBOR decode itself fails structurally —
    // load() must still degrade to empty rather than throw. This is deliberately NOT reachable via
    // the public write() API (which only ever encodes well-formed bodies); it is exercised directly
    // to prove the decode-time catch is real, not merely unreachable dead code.
    CborWriter w = new CborWriter();
    w.writeArrayHeader(3).writeText("bean-ledger-checkpoint").writeUInt(1).writeInt(42L);
    writeRawFile(dir, w.toByteArray());

    Optional<LedgerCheckpoint> loaded = assertDoesNotThrow(() -> LedgerCheckpointStore.load(dir));
    assertTrue(loaded.isEmpty());
  }

  @Test
  void flippedByteIsRejectedBySha256Mismatch(@TempDir Path dir) throws IOException {
    LedgerCheckpointStore.write(dir, sampleCheckpoint(77L, 9L));
    Path file = LedgerCheckpointStore.defaultPath(dir);
    byte[] bytes = Files.readAllBytes(file);
    bytes[5] ^= 0x01; // flip one bit well inside the body
    Files.write(file, bytes);

    Optional<LedgerCheckpoint> loaded = assertDoesNotThrow(() -> LedgerCheckpointStore.load(dir));
    assertTrue(loaded.isEmpty(), "a single flipped byte must fail the sha256 integrity check");
  }

  @Test
  void truncatedBelowTheChecksumTrailerIsRejected(@TempDir Path dir) throws IOException {
    LedgerCheckpointStore.write(dir, sampleCheckpoint(1L, 4L));
    Path file = LedgerCheckpointStore.defaultPath(dir);
    Files.write(file, new byte[] {1, 2, 3}); // shorter than the 32-byte sha256 trailer alone

    Optional<LedgerCheckpoint> loaded = assertDoesNotThrow(() -> LedgerCheckpointStore.load(dir));
    assertTrue(loaded.isEmpty());
  }

  @Test
  void truncatedMidBodyIsRejected(@TempDir Path dir) throws IOException {
    LedgerCheckpointStore.write(dir, sampleCheckpoint(999L, 6L));
    Path file = LedgerCheckpointStore.defaultPath(dir);
    byte[] full = Files.readAllBytes(file);
    assertTrue(full.length > 64, "fixture too small to exercise a mid-body truncation");
    byte[] truncated = new byte[full.length - 20]; // still well above the 32-byte trailer alone
    System.arraycopy(full, 0, truncated, 0, truncated.length);
    Files.write(file, truncated);

    Optional<LedgerCheckpoint> loaded = assertDoesNotThrow(() -> LedgerCheckpointStore.load(dir));
    assertTrue(loaded.isEmpty());
  }

  @Test
  void emptyFileIsRejected(@TempDir Path dir) throws IOException {
    Files.createDirectories(dir);
    Files.write(LedgerCheckpointStore.defaultPath(dir), new byte[0]);

    Optional<LedgerCheckpoint> loaded = assertDoesNotThrow(() -> LedgerCheckpointStore.load(dir));
    assertTrue(loaded.isEmpty());
  }

  // ---- atomicity ----------------------------------------------------------------------------

  @Test
  void aStrayTmpFileNeverMasqueradesAsTheRealCheckpoint(@TempDir Path dir) throws IOException {
    LedgerCheckpoint valid = sampleCheckpoint(42L, 15L);
    LedgerCheckpointStore.write(dir, valid);

    // Simulate a leftover temp file from a prior crashed write (e.g. a crash before the
    // ATOMIC_MOVE ran) — garbage bytes, never moved into place.
    Files.write(dir.resolve(LedgerCheckpointStore.FILE_NAME + ".tmp"), randomBytes(64, 100L));

    Optional<LedgerCheckpoint> loaded = LedgerCheckpointStore.load(dir);
    assertTrue(loaded.isPresent());
    assertEquals(valid.settledPoint(), loaded.get().settledPoint());
    assertArrayEquals(valid.sigma(), loaded.get().sigma());
  }

  @Test
  void aWriteThatNeverReachesTheAtomicMoveLeavesTheOldCheckpointIntact(@TempDir Path dir)
      throws IOException, NoSuchAlgorithmException {
    LedgerCheckpoint oldCp = sampleCheckpoint(1_000L, 21L);
    LedgerCheckpointStore.write(dir, oldCp);

    // Hand-construct what a real write() of a DIFFERENT checkpoint would put in the temp file,
    // but stop short of the rename — the crash window write() itself would leave if it died right
    // after Files.write(tmp, …) but before Files.move(tmp, file, ATOMIC_MOVE).
    LedgerCheckpoint neverCommitted = sampleCheckpoint(2_000L, 32L);
    byte[] wouldBeBody = encodeLikeStore(neverCommitted);
    byte[] digest = MessageDigest.getInstance("SHA-256").digest(wouldBeBody);
    byte[] tmpContents = new byte[wouldBeBody.length + digest.length];
    System.arraycopy(wouldBeBody, 0, tmpContents, 0, wouldBeBody.length);
    System.arraycopy(digest, 0, tmpContents, wouldBeBody.length, digest.length);
    Files.write(dir.resolve(LedgerCheckpointStore.FILE_NAME + ".tmp"), tmpContents);

    // The real file must still be exactly the old, fully-committed checkpoint — a reader never
    // observes the tmp file's content under the real name.
    Optional<LedgerCheckpoint> loaded = LedgerCheckpointStore.load(dir);
    assertTrue(loaded.isPresent());
    assertEquals(oldCp.settledPoint(), loaded.get().settledPoint());
    assertArrayEquals(oldCp.sigma(), loaded.get().sigma());
    assertArrayEquals(oldCp.governance(), loaded.get().governance());

    // A subsequent REAL write completes the transition cleanly, and leaves no stray tmp file.
    LedgerCheckpointStore.write(dir, neverCommitted);
    Optional<LedgerCheckpoint> afterRealWrite = LedgerCheckpointStore.load(dir);
    assertTrue(afterRealWrite.isPresent());
    assertEquals(neverCommitted.settledPoint(), afterRealWrite.get().settledPoint());
    assertFalse(
        Files.exists(dir.resolve(LedgerCheckpointStore.FILE_NAME + ".tmp")),
        "a completed write must not leave a stray .tmp file behind");
  }

  @Test
  void everyIntermediateStateAcrossRepeatedWritesIsFullyLoadableNeverPartial(@TempDir Path dir)
      throws IOException {
    // Repeated writes: after each one, the store must be either the previous full checkpoint or
    // the new full checkpoint — asserted after every single write in sequence.
    for (int i = 0; i < 5; i++) {
      LedgerCheckpoint cp = sampleCheckpoint(i * 1000L, i + 1L);
      LedgerCheckpointStore.write(dir, cp);
      Optional<LedgerCheckpoint> loaded = LedgerCheckpointStore.load(dir);
      assertTrue(loaded.isPresent(), "checkpoint " + i + " must be immediately loadable");
      assertEquals(cp.settledPoint(), loaded.get().settledPoint());
      assertArrayEquals(cp.sigma(), loaded.get().sigma());
      assertArrayEquals(cp.governance(), loaded.get().governance());
    }
  }

  // ---- helpers mirroring the store's private encoding, for white-box negative fixtures ------

  /** Writes {@code body ++ sha256(body)} directly under {@code dir}'s canonical file name. */
  private static void writeRawFile(Path dir, byte[] body) throws IOException {
    Files.createDirectories(dir);
    byte[] digest;
    try {
      digest = MessageDigest.getInstance("SHA-256").digest(body);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
    byte[] out = new byte[body.length + digest.length];
    System.arraycopy(body, 0, out, 0, body.length);
    System.arraycopy(digest, 0, out, body.length, digest.length);
    Files.write(LedgerCheckpointStore.defaultPath(dir), out);
  }

  /** Re-derives the exact body encoding {@link LedgerCheckpointStore#write} would produce. */
  private static byte[] encodeLikeStore(LedgerCheckpoint cp) {
    Point p = cp.settledPoint();
    CborWriter w = new CborWriter();
    w.writeArrayHeader(6)
        .writeText(LedgerCheckpointStore.MAGIC)
        .writeUInt(LedgerCheckpointStore.FORMAT_VERSION)
        .writeInt(p.slotNo())
        .writeBytes(p.hash())
        .writeBytes(cp.sigma())
        .writeBytes(cp.governance());
    return w.toByteArray();
  }
}
