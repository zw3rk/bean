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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.management.ThreadMXBean;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.Point;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The streaming writer of {@link LedgerCheckpointStore} (FS-P2): it must produce exactly the file
 * the former buffer-everything writer produced, allocate a bounded amount whatever the payload
 * size, and keep the crash-safety sequence (previous checkpoint intact, no temp left behind on failure).
 */
final class LedgerCheckpointStoreStreamingTest {

  /** The reference: the former writer, which built body and file in the heap. */
  private static byte[] oldFileBytes(LedgerCheckpoint cp) throws Exception {
    Point p = cp.settledPoint();
    CborWriter w = new CborWriter();
    w.writeArrayHeader(6)
        .writeText(LedgerCheckpointStore.MAGIC)
        .writeUInt(LedgerCheckpointStore.FORMAT_VERSION)
        .writeInt(p.slotNo())
        .writeBytes(p.hash())
        .writeBytes(cp.sigma())
        .writeBytes(cp.governance());
    byte[] body = w.toByteArray();
    byte[] digest = MessageDigest.getInstance("SHA-256").digest(body);
    byte[] out = new byte[body.length + digest.length];
    System.arraycopy(body, 0, out, 0, body.length);
    System.arraycopy(digest, 0, out, body.length, digest.length);
    return out;
  }

  private static byte[] random(int len, long seed) {
    byte[] b = new byte[len];
    new Random(seed).nextBytes(b);
    return b;
  }

  private static LedgerCheckpoint cp(long slot, int sigmaLen, int govLen) {
    return new LedgerCheckpoint(
        Point.at(slot, random(32, slot)), random(sigmaLen, slot + 1), random(govLen, slot + 2));
  }

  private static void assertSameAsOldWriter(Path dir, LedgerCheckpoint cp) throws Exception {
    LedgerCheckpointStore.write(dir, cp);
    byte[] expected = oldFileBytes(cp);
    byte[] actual = Files.readAllBytes(LedgerCheckpointStore.defaultPath(dir));
    assertArrayEquals(expected, actual, "file must be byte-identical to the former writer's");
    Optional<LedgerCheckpoint> loaded = LedgerCheckpointStore.load(dir);
    assertTrue(loaded.isPresent());
    assertEquals(cp.settledPoint(), loaded.get().settledPoint());
    assertArrayEquals(cp.sigma(), loaded.get().sigma());
    assertArrayEquals(cp.governance(), loaded.get().governance());
  }

  @Test
  void byteStringHeaderMatchesTheCborWriterAtEveryLengthClassBoundary() {
    for (int len :
        new int[] {0, 1, 23, 24, 25, 255, 256, 257, 65_535, 65_536, 65_537, 1 << 20}) {
      byte[] viaWriter = new CborWriter().writeBytes(new byte[len]).toByteArray();
      byte[] header = LedgerCheckpointStore.byteStringHeader(len);
      assertArrayEquals(
          java.util.Arrays.copyOf(viaWriter, header.length), header, "header for length " + len);
      assertEquals(viaWriter.length - len, header.length, "header size for length " + len);
    }
  }

  @Test
  void emptyAndSmallPayloadsAreByteIdenticalToTheOldWriter(@TempDir Path dir) throws Exception {
    int[][] sizes = {
      {0, 0}, {0, 5}, {5, 0}, {23, 24}, {255, 256}, {65_535, 65_536}, {4096, 512}, {3_000_000, 17}
    };
    for (int i = 0; i < sizes.length; i++) {
      assertSameAsOldWriter(dir, cp(1000L + i, sizes[i][0], sizes[i][1]));
    }
  }

  @Test
  void aSixtyFourMebibyteCheckpointIsByteIdenticalToTheOldWriter(@TempDir Path dir)
      throws Exception {
    assertSameAsOldWriter(dir, cp(777_777L, 64 << 20, 1 << 20));
  }

  @Test
  void writeAllocatesABoundedAmountThatDoesNotGrowWithThePayload(@TempDir Path dir)
      throws Exception {
    ThreadMXBean mx = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    LedgerCheckpoint big = cp(42L, 64 << 20, 1 << 20);
    LedgerCheckpoint small = cp(42L, 4096, 512);
    LedgerCheckpointStore.write(dir, small); // warm up classes and the temp direct buffer

    long budget = 256 * 1024; // fixed; the 64 MiB payload must not move it
    long smallBytes = allocatedBy(mx, () -> LedgerCheckpointStore.write(dir, small));
    long bigBytes = allocatedBy(mx, () -> LedgerCheckpointStore.write(dir, big));
    System.out.println("FS-P2 alloc small=" + smallBytes + " big=" + bigBytes);
    assertTrue(
        bigBytes < budget, "64 MiB write allocated " + bigBytes + " bytes, budget " + budget);
    assertTrue(
        bigBytes < smallBytes + 64 * 1024,
        "allocation grew with payload: small=" + smallBytes + " big=" + bigBytes);

    // The test must be able to fail: the former writer allocates several times the payload.
    long oldBytes = allocatedBy(mx, () -> oldFileBytes(big));
    System.out.println("FS-P2 alloc old-writer big=" + oldBytes);
    assertTrue(
        oldBytes > 2L * (64 << 20), "reference writer allocated only " + oldBytes + " bytes");
  }

  @Test
  void aFailureMidWriteLeavesThePreviousCheckpointAndNoTempFile(@TempDir Path dir)
      throws Exception {
    LedgerCheckpoint previous = cp(100L, 3 << 20, 1000);
    LedgerCheckpointStore.write(dir, previous);
    byte[] before = Files.readAllBytes(LedgerCheckpointStore.defaultPath(dir));
    LedgerCheckpoint next = cp(200L, 3 << 20, 1000);

    // fail on an I/O error part-way through the sigma payload (after the header and 1 MiB)
    assertThrows(
        IOException.class,
        () ->
            LedgerCheckpointStore.write(
                dir,
                next,
                offset -> {
                  if (offset > (1 << 20)) {
                    throw new IOException("disk full");
                  }
                }));
    assertPreviousIntactNoTemp(dir, before, previous);

    // fail on an unchecked exception just before the digest trailer
    assertThrows(
        IllegalStateException.class,
        () ->
            LedgerCheckpointStore.write(
                dir,
                next,
                offset -> {
                  if (offset >= (3 << 20) + 1000) {
                    throw new IllegalStateException("boom");
                  }
                }));
    assertPreviousIntactNoTemp(dir, before, previous);

    // and the next healthy write still replaces it
    LedgerCheckpointStore.write(dir, next);
    assertEquals(next.settledPoint(), LedgerCheckpointStore.load(dir).orElseThrow().settledPoint());
  }

  private static void assertPreviousIntactNoTemp(Path dir, byte[] before, LedgerCheckpoint previous)
      throws IOException {
    assertArrayEquals(before, Files.readAllBytes(LedgerCheckpointStore.defaultPath(dir)));
    assertEquals(
        previous.settledPoint(), LedgerCheckpointStore.load(dir).orElseThrow().settledPoint());
    try (Stream<Path> files = Files.list(dir)) {
      List<String> names = files.map(p -> p.getFileName().toString()).toList();
      assertEquals(List.of(LedgerCheckpointStore.FILE_NAME), names, "no temp file may remain");
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static long allocatedBy(ThreadMXBean mx, ThrowingRunnable r) throws Exception {
    long id = Thread.currentThread().threadId();
    long b0 = mx.getThreadAllocatedBytes(id);
    r.run();
    return mx.getThreadAllocatedBytes(id) - b0;
  }

  @Test
  void streamedSigmaFileIsByteIdenticalToTheBufferedWriter(@TempDir Path dir) throws Exception {
    for (int sigmaLen : new int[] {0, 23, 24, 255, 256, 65_535, 65_536, 3 * (1 << 20) + 17}) {
      LedgerCheckpoint cp = cp(900L + sigmaLen, sigmaLen, 40);
      Path viaStream = Files.createTempDirectory(dir, "stream");
      int[] runs = {0};
      LedgerCheckpointStore.write(
          viaStream,
          cp.settledPoint(),
          out -> {
            runs[0]++;
            // a producer that emits in odd-sized pieces, as a flushing CborWriter does
            for (int off = 0; off < sigmaLen; off += 7_001) {
              out.write(cp.sigma(), off, Math.min(7_001, sigmaLen - off));
            }
          },
          cp.governance());
      assertEquals(2, runs[0], "counted once, written once");
      assertArrayEquals(
          oldFileBytes(cp),
          Files.readAllBytes(LedgerCheckpointStore.defaultPath(viaStream)),
          "sigmaLen " + sigmaLen);
      assertArrayEquals(cp.sigma(), LedgerCheckpointStore.load(viaStream).orElseThrow().sigma());
    }
  }

  @Test
  void aSigmaThatChangesLengthBetweenPassesPublishesNothing(@TempDir Path dir) throws Exception {
    LedgerCheckpoint previous = cp(10, 100, 10);
    LedgerCheckpointStore.write(dir, previous);
    byte[] before = Files.readAllBytes(LedgerCheckpointStore.defaultPath(dir));
    int[] runs = {0};
    assertThrows(
        IOException.class,
        () ->
            LedgerCheckpointStore.write(
                dir,
                Point.at(11, random(32, 11)),
                out -> out.write(new byte[runs[0]++ == 0 ? 50 : 51]),
                new byte[3]));
    assertPreviousIntactNoTemp(dir, before, previous);
  }
}
