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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * S2c: {@link TxRangeRootStoreFile#open} cross-checks a CRC-valid checkpoint's peaks and settledEnd
 * against the records it walks (negative: stale/foreign checkpoint refused; positive: an honest
 * store, including one with empty windows and many records, reopens to the same root).
 */
final class TxRangeRootStoreFileCheckpointCrossCheckTest {

  private static final int MAGIC = 764824073;

  private static byte[] hash(int fill) {
    byte[] h = new byte[TxRangeRootStore.HASH_SIZE];
    Arrays.fill(h, (byte) fill);
    return h;
  }

  private static void twoRecords(Path dir, int a, int b) throws IOException {
    try (TxRangeRootStoreFile s = TxRangeRootStoreFile.open(dir, MAGIC)) {
      s.append(0, hash(a));
      s.append(15, hash(b));
    }
  }

  @Test
  void aForeignCheckpointWithTheSameRecordCountIsRefused(@TempDir Path dirA, @TempDir Path dirB)
      throws IOException {
    twoRecords(dirA, 1, 2);
    twoRecords(dirB, 7, 8);
    Files.copy(
        dirB.resolve("ctx-ranges.ckpt"),
        dirA.resolve("ctx-ranges.ckpt"),
        java.nio.file.StandardCopyOption.REPLACE_EXISTING);

    IOException e = assertThrows(IOException.class, () -> TxRangeRootStoreFile.open(dirA, MAGIC));
    assertTrue(e.getMessage().contains("peaks disagree"), e.getMessage());
  }

  @Test
  void aCheckpointWhoseSettledEndIsBelowTheLastRecordIsRefused(@TempDir Path dir)
      throws IOException {
    twoRecords(dir, 1, 2);
    List<TxRangeRootStore.Peak> peaks;
    try (TxRangeRootStoreFile s = TxRangeRootStoreFile.open(dir, MAGIC)) {
      peaks = s.peaks();
    }
    TxRangeRootStore.Checkpoint lying = new TxRangeRootStore.Checkpoint(2, 15, peaks);
    Files.write(dir.resolve("ctx-ranges.ckpt"), lying.encode());

    IOException e = assertThrows(IOException.class, () -> TxRangeRootStoreFile.open(dir, MAGIC));
    assertTrue(e.getMessage().contains("settledEnd"), e.getMessage());
  }

  @Test
  void anHonestStoreWithEmptyWindowsAndManyRecordsReopensToTheSameRoot(@TempDir Path dir)
      throws IOException {
    byte[] before;
    long end;
    try (TxRangeRootStoreFile s = TxRangeRootStoreFile.open(dir, MAGIC)) {
      s.appendEmpty(0);
      long start = 15;
      for (int i = 0; i < 5000; i++) {
        s.append(start, hash(i & 0xFF));
        start += 15;
      }
      s.appendEmpty(start);
      end = s.settledEnd();
      before = s.rootWithTail(List.of());
    }
    try (TxRangeRootStoreFile s = TxRangeRootStoreFile.open(dir, MAGIC)) {
      assertEquals(end, s.settledEnd());
      assertArrayEquals(before, s.rootWithTail(List.of()));
    }
  }
}
