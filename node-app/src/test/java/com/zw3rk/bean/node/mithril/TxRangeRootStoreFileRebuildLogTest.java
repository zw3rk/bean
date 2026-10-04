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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Round-2 item 4 says recovery is "an explicit, logged rebuild operation": every {@link
 * TxRangeRootStoreFile#rebuild} must leave one log line, and a discard message must not call a
 * large undecodable span a "torn record".
 */
class TxRangeRootStoreFileRebuildLogTest {

  private static final int NETWORK_MAGIC = 764824073;

  private static byte[] hash(int seed) {
    byte[] b = new byte[32];
    Arrays.fill(b, (byte) seed);
    return b;
  }

  /**
   * The node's {@code BeanLoggerFinder} routes {@link System.Logger} to stdout (INFO) and stderr
   * (WARNING/ERROR), so the lines are captured from the two streams.
   */
  private static List<String> captureRebuild(Path dir) throws IOException {
    PrintStream oldOut = System.out;
    PrintStream oldErr = System.err;
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    PrintStream capture = new PrintStream(buf, true, StandardCharsets.UTF_8);
    System.setOut(capture);
    System.setErr(capture);
    try {
      TxRangeRootStoreFile.rebuild(dir, NETWORK_MAGIC).close();
    } finally {
      System.setOut(oldOut);
      System.setErr(oldErr);
    }
    return buf.toString(StandardCharsets.UTF_8)
        .lines()
        .filter(l -> l.startsWith("rebuild:"))
        .toList();
  }

  private static void twoRecords(Path dir) throws IOException {
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      store.append(0, hash(1));
      store.append(15, hash(2));
    }
  }

  private static void appendBytes(Path dir, int n) throws IOException {
    try (FileChannel ch =
        FileChannel.open(dir.resolve("ctx-ranges.bin"), StandardOpenOption.WRITE)) {
      byte[] junk = new byte[n];
      Arrays.fill(junk, (byte) 0xFF);
      ch.write(ByteBuffer.wrap(junk), ch.size());
    }
  }

  @Test
  void aRebuildAfterAMissingCheckpointLogsDirectoryRecordsSettledEndAndDiscard(@TempDir Path dir)
      throws IOException {
    twoRecords(dir);
    Files.delete(dir.resolve("ctx-ranges.ckpt"));
    List<String> lines = captureRebuild(dir);
    assertEquals(1, lines.size(), lines.toString());
    String line = lines.get(0);
    assertTrue(line.contains(dir.toString()), line);
    assertTrue(line.contains("records=2"), line);
    assertTrue(line.contains("settledEnd=30"), line);
    assertTrue(line.contains("discardedBytes=0"), line);
  }

  @Test
  void aShortTrailingSpanIsCalledATornRecord(@TempDir Path dir) throws IOException {
    twoRecords(dir);
    appendBytes(dir, 10);
    List<String> lines = captureRebuild(dir);
    String all = String.join("\n", lines);
    assertTrue(all.contains("torn"), all);
    assertTrue(all.contains("discardedBytes=10"), all);
  }

  @Test
  void aLargeUndecodableSpanIsNotCalledATornRecord(@TempDir Path dir) throws IOException {
    twoRecords(dir);
    appendBytes(dir, 200);
    List<String> lines = captureRebuild(dir);
    String all = String.join("\n", lines);
    assertFalse(all.contains("torn"), all);
    assertTrue(all.contains("undecodable"), all);
    assertTrue(all.contains("discardedBytes=200"), all);
  }
}
