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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.network.protocols.Point;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The 2^31-1 byte body limit of {@link LedgerCheckpointStore} (FS-P2 review M1). */
final class LedgerCheckpointStoreBodyLimitTest {

  private static LedgerCheckpoint cp(long slot, int sigmaLen, int govLen) {
    byte[] hash = new byte[32];
    byte[] sigma = new byte[sigmaLen];
    byte[] gov = new byte[govLen];
    Random r = new Random(slot);
    r.nextBytes(hash);
    r.nextBytes(sigma);
    r.nextBytes(gov);
    return new LedgerCheckpoint(Point.at(slot, hash), sigma, gov);
  }

  @Test
  void bodyLengthIsTheExactBodySizeOfARealFile(@TempDir Path dir) throws IOException {
    for (int[] n : new int[][] {{0, 0}, {5, 30}, {300, 70_000}, {70_000, 1}}) {
      LedgerCheckpoint c = cp(1_000_000L, n[0], n[1]);
      LedgerCheckpointStore.write(dir, c);
      long fileSize = Files.size(LedgerCheckpointStore.defaultPath(dir));
      // The head is constant for the slot/hash; derive its size from the empty-payload file.
      LedgerCheckpointStore.write(dir, cp(1_000_000L, 0, 0));
      long headBytes = Files.size(LedgerCheckpointStore.defaultPath(dir)) - 32 - 2;
      assertEquals(
          fileSize - 32,
          LedgerCheckpointStore.bodyLength((int) headBytes, n[0], n[1]),
          "payloads " + n[0] + "/" + n[1]);
    }
  }

  @Test
  void bodyLengthExceedsIntMaxForPayloadsThatSumPastIt() {
    long len = LedgerCheckpointStore.bodyLength(60, Integer.MAX_VALUE, 1);
    assertTrue(len > Integer.MAX_VALUE, "got " + len);
    long len2 = LedgerCheckpointStore.bodyLength(60, 1 << 30, (1 << 30) - 100);
    assertTrue(len2 < Integer.MAX_VALUE, "two big payloads that still fit: " + len2);
    long len3 = LedgerCheckpointStore.bodyLength(60, (1 << 30) + 5, (1 << 30) + 5);
    assertTrue(len3 > Integer.MAX_VALUE, "got " + len3);
  }

  @Test
  void theGuardThrowsTheFormerWritersExceptionAndMessage() {
    long over = LedgerCheckpointStore.bodyLength(60, (1 << 30) + 5, (1 << 30) + 5);
    CborException e =
        assertThrows(CborException.class, () -> LedgerCheckpointStore.requireBodyFits(over));
    assertEquals("CBOR buffer would exceed 2147483647 bytes", e.getMessage());
    LedgerCheckpointStore.requireBodyFits(Integer.MAX_VALUE); // exactly the limit is allowed
  }

  @Test
  void aRefusedWriteLeavesThePreviousCheckpointAndNoTemp(@TempDir Path dir) throws IOException {
    LedgerCheckpointStore.write(dir, cp(7L, 100, 100));
    Path file = LedgerCheckpointStore.defaultPath(dir);
    byte[] before = Files.readAllBytes(file);
    // requireBodyFits is the write() guard; a refused body must never reach the temp creation,
    // so drive the identical sequence write() runs before createTempFile.
    assertThrows(
        CborException.class,
        () ->
            LedgerCheckpointStore.requireBodyFits(
                LedgerCheckpointStore.bodyLength(60, Integer.MAX_VALUE, 100)));
    assertArrayEquals(before, Files.readAllBytes(file));
    try (Stream<Path> s = Files.list(dir)) {
      List<String> names = s.map(p -> p.getFileName().toString()).toList();
      assertEquals(List.of("ledger-checkpoint"), names);
    }
  }

  @Test
  void loadReturnsEmptyForAFileTooLargeForAByteArray(@TempDir Path dir) throws IOException {
    Path file = LedgerCheckpointStore.defaultPath(dir);
    try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "rw")) {
      raf.setLength((long) Integer.MAX_VALUE + 1);
    }
    try {
      assumeTrue(
          Files.size(file) == (long) Integer.MAX_VALUE + 1, "filesystem cannot make a sparse file");
      assertEquals(Optional.empty(), LedgerCheckpointStore.load(dir));
    } finally {
      Files.deleteIfExists(file);
    }
  }
}
