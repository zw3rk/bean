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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Edge cases of {@link TxRangeRootStoreFile#open}'s trailing-span rule and {@link
 * TxRangeRootStoreFile#rebuild}'s replay (round 2b, supervisor).
 */
final class TxRangeRootStoreFileRecoveryEdgeTest {

  private static final int MAGIC = 764824073;

  private static byte[] hash(int fill) {
    byte[] h = new byte[TxRangeRootStore.HASH_SIZE];
    Arrays.fill(h, (byte) fill);
    return h;
  }

  private static void appendRaw(Path dataFile, byte[] bytes) throws IOException {
    try (FileChannel ch = FileChannel.open(dataFile, StandardOpenOption.WRITE)) {
      ch.write(ByteBuffer.wrap(bytes), ch.size());
    }
  }

  private static void twoCommittedRecords(Path dir) throws IOException {
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, MAGIC)) {
      store.append(0, hash(1));
      store.append(15, hash(2));
    }
  }

  @Test
  void aCompleteRecordPlusMoreBytesIsTwoRecordsAndIsRefusedWithoutTruncating(@TempDir Path dir)
      throws IOException {
    twoCommittedRecords(dir);
    Path dataFile = dir.resolve("ctx-ranges.bin");
    byte[] complete = new TxRangeRootStore.RangeRoot(30, hash(3)).encode();
    assertEquals(41, complete.length);
    byte[] extra = new byte[20];
    Arrays.fill(extra, (byte) 0x7E);
    appendRaw(dataFile, complete);
    appendRaw(dataFile, extra);
    long size = Files.size(dataFile);

    IOException e = assertThrows(IOException.class, () -> TxRangeRootStoreFile.open(dir, MAGIC));
    assertTrue(e.getMessage().contains("more than one record"), e.getMessage());
    assertEquals(size, Files.size(dataFile), "a refused open must not truncate anything");

    try (TxRangeRootStoreFile rebuilt = TxRangeRootStoreFile.rebuild(dir, MAGIC)) {
      assertEquals(45L, rebuilt.settledEnd()); // the complete third record is replayed
      assertEquals(
          TxRangeRootStore.HEADER_SIZE + 3L * TxRangeRootStore.RECORD_SIZE, Files.size(dataFile));
    }
  }
}
