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
package com.zw3rk.bean.node.bench;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Spec for {@link BlockCorpus}: a round-trips byte-for-byte, and a tampered or truncated corpus is
 * rejected at load — the integrity guard that stops a corrupted corpus silently changing the
 * measured workload.
 */
class BlockCorpusTest {

  private static BlockCorpus.ExportBlock block(long slot, long blockNo, int b) {
    byte[] hash = new byte[32];
    hash[0] = (byte) b;
    byte[] raw = new byte[] {(byte) b, (byte) (b + 1), (byte) (b + 2)};
    return new BlockCorpus.ExportBlock(slot, blockNo, hash, raw);
  }

  private static BlockCorpus.ExportMeta meta() {
    byte[] snapHash = new byte[32];
    snapHash[0] = (byte) 0xAA;
    return new BlockCorpus.ExportMeta("preprod", 99L, snapHash, "abc1234", "2026-06-14");
  }

  private static void export(Path dir, List<BlockCorpus.ExportBlock> blocks) throws IOException {
    BlockCorpus.export(dir, meta(), blocks.iterator());
  }

  @Test
  void roundTrips(@TempDir Path dir) throws IOException {
    var blocks = List.of(block(100, 10, 1), block(101, 11, 2), block(103, 12, 3));
    export(dir, blocks);

    try (BlockCorpus c = BlockCorpus.load(dir)) {
      assertEquals(3, c.size());
      assertEquals(100, c.startSlot());
      assertEquals(103, c.endSlot());
      assertEquals(103, c.tipSlot());
      assertEquals(12, c.tipBlockNo());
      assertEquals(99, c.snapshotSlot());
      assertEquals("preprod", c.network());
      assertEquals(9, c.totalBytes()); // 3 blocks * 3 bytes
      assertEquals(101, c.slot(1));
      assertEquals(11, c.blockNo(1));
      assertArrayEquals(new byte[] {1, 2, 3}, c.raw(0));
      assertArrayEquals(new byte[] {2, 3, 4}, c.raw(1));
      assertArrayEquals(new byte[] {3, 4, 5}, c.raw(2));
      byte[] expectedTip = new byte[32];
      expectedTip[0] = 3;
      assertArrayEquals(expectedTip, c.tipHash());
    }
  }

  @Test
  void writesAJqReadableManifest(@TempDir Path dir) throws IOException {
    export(dir, List.of(block(100, 10, 1), block(101, 11, 2)));
    String manifest = Files.readString(dir.resolve("manifest.json"), StandardCharsets.UTF_8);
    assertTrue(manifest.contains("\"network\":\"preprod\""), manifest);
    assertTrue(manifest.contains("\"blockCount\":2"), manifest);
    assertTrue(manifest.contains("\"startSlot\":100"), manifest);
    assertTrue(manifest.contains("\"expectedTip\""), manifest);
    assertTrue(manifest.contains("\"snapshotPoint\""), manifest);
  }

  @Test
  void rejectsEmptyExport(@TempDir Path dir) {
    assertThrows(
        IllegalArgumentException.class,
        () -> BlockCorpus.export(dir, meta(), List.<BlockCorpus.ExportBlock>of().iterator()));
  }

  @Test
  void rejectsTamperedData(@TempDir Path dir) throws IOException {
    export(dir, List.of(block(100, 10, 1), block(101, 11, 2)));
    // Flip one byte in blocks.dat — the SHA-256 must catch it.
    Path dat = dir.resolve("blocks.dat");
    byte[] bytes = Files.readAllBytes(dat);
    bytes[0] ^= 0x01;
    Files.write(dat, bytes);
    IOException ex = assertThrows(IOException.class, () -> BlockCorpus.load(dir));
    assertTrue(ex.getMessage().contains("integrity"), ex.getMessage());
  }

  @Test
  void rejectsTruncatedData(@TempDir Path dir) throws IOException {
    export(dir, List.of(block(100, 10, 1), block(101, 11, 2)));
    Path dat = dir.resolve("blocks.dat");
    byte[] bytes = Files.readAllBytes(dat);
    Files.write(dat, java.util.Arrays.copyOf(bytes, bytes.length - 1));
    assertThrows(IOException.class, () -> BlockCorpus.load(dir));
  }

  @Test
  void rejectsBadMagic(@TempDir Path dir) throws IOException {
    export(dir, List.of(block(100, 10, 1)));
    Path idx = dir.resolve("blocks.idx");
    byte[] bytes = Files.readAllBytes(idx);
    bytes[0] ^= 0xFF; // corrupt the magic
    Files.write(idx, bytes);
    IOException ex = assertThrows(IOException.class, () -> BlockCorpus.load(dir));
    assertTrue(ex.getMessage().contains("magic"), ex.getMessage());
  }
}
