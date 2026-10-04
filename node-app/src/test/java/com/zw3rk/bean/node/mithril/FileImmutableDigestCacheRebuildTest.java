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

import com.zw3rk.bean.storage.ImmutableDb;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link FileImmutableDigestCache#rebuild}: the explicit, logged, never-automatic recovery after
 * {@code open} refuses (interface javadoc, plan section 8 item 4).
 */
final class FileImmutableDigestCacheRebuildTest {

  private static final int MAGIC = 1;
  private static final ImmutableChunkInfo TINY = new ImmutableChunkInfo(10, true);

  private static byte[] body(int seed) {
    return new byte[] {
      (byte) 0x82, 0x06, (byte) 0x82, 0x43, (byte) seed, (byte) (seed + 1), (byte) (seed + 2), 0x40
    };
  }

  private static byte[] hash(int seed) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) seed);
    return h;
  }

  private static ImmutableDb store(Path dir, long firstBlockNo, long... slots) {
    ImmutableDb db = new ImmutableDb(dir);
    for (int i = 0; i < slots.length; i++) {
      db.append(firstBlockNo + i, slots[i], hash(0x40 + i), new byte[] {0}, body(0x10 + i));
    }
    return db;
  }

  /** Chunks 0 and 1 sealed, chunk 2 the open tip. */
  private static ImmutableDb genesisStore(Path dir) {
    return store(dir, 0, 0, 5, 12, 15, 22);
  }

  @Test
  void rebuildRecoversARefusedCacheFromTheChainStoreByteForByte(@TempDir Path dir)
      throws IOException {
    ImmutableDb db = genesisStore(dir.resolve("db"));
    Path mithril = dir.resolve("mithril");
    IncrementalTrioDigester digester = new IncrementalTrioDigester(TINY);
    byte[] root;
    try (FileImmutableDigestCache c = FileImmutableDigestCache.open(mithril, MAGIC)) {
      assertEquals(2, digester.extend(db, c));
      root = c.merkleRoot(1);
    }
    Path bin = mithril.resolve("cdb-digests.bin");
    byte[] good = Files.readAllBytes(bin);
    try (RandomAccessFile raf = new RandomAccessFile(bin.toFile(), "rw")) {
      raf.seek(ImmutableDigestCache.HEADER_SIZE + 5);
      raf.write(0x55);
    }
    assertThrows(IOException.class, () -> FileImmutableDigestCache.open(mithril, MAGIC));

    ByteArrayOutputStream err = new ByteArrayOutputStream();
    PrintStream saved = System.err;
    try (FileImmutableDigestCache rebuilt = rebuildCapturing(mithril, db, digester, 2, err)) {
      assertEquals(2L, rebuilt.contiguousFrom0());
      assertArrayEquals(root, rebuilt.merkleRoot(1));
    } finally {
      System.setErr(saved);
    }
    assertTrue(err.toString().contains("rebuild"), "rebuild must be logged:\n" + err);
    assertArrayEquals(good, Files.readAllBytes(bin));
    try (FileImmutableDigestCache c = FileImmutableDigestCache.open(mithril, MAGIC)) {
      assertEquals(2L, c.contiguousFrom0());
    }
  }

  private static FileImmutableDigestCache rebuildCapturing(
      Path mithril,
      ImmutableDb db,
      IncrementalTrioDigester digester,
      long count,
      ByteArrayOutputStream err)
      throws IOException {
    System.setErr(new PrintStream(err, true));
    return FileImmutableDigestCache.rebuild(mithril, MAGIC, db, digester, count);
  }

  @Test
  void rebuildRefusesWhenTheStoreDoesNotHoldTheHistoryAndLeavesTheOldFilesAlone(@TempDir Path dir)
      throws IOException {
    // A snapshot-booted store: no genesis, so chunk 0 cannot be re-hashed from it.
    Path mithril = dir.resolve("mithril");
    try (FileImmutableDigestCache c = FileImmutableDigestCache.open(mithril, MAGIC)) {
      for (int i = 0; i < 3; i++) {
        byte[] d = new byte[32];
        Arrays.fill(d, (byte) (i + 1));
        c.append(i, new ImmutableDigestCache.Trio(d, d, d));
      }
    }
    byte[] binBefore = Files.readAllBytes(mithril.resolve("cdb-digests.bin"));
    byte[] crcBefore = Files.readAllBytes(mithril.resolve("cdb-digests.bin.crc"));
    ImmutableDb db = store(dir.resolve("db"), 5, 12, 15, 22, 25, 35);
    IOException e =
        assertThrows(
            IOException.class,
            () ->
                FileImmutableDigestCache.rebuild(
                    mithril, MAGIC, db, new IncrementalTrioDigester(TINY), 3));
    assertTrue(e.getMessage().contains("re-copy"), e.getMessage());
    assertArrayEquals(binBefore, Files.readAllBytes(mithril.resolve("cdb-digests.bin")));
    assertArrayEquals(crcBefore, Files.readAllBytes(mithril.resolve("cdb-digests.bin.crc")));
  }

  @Test
  void rebuildRefusesWhenTheStoreCanSupplyFewerChunksThanRequested(@TempDir Path dir)
      throws IOException {
    ImmutableDb db = genesisStore(dir.resolve("db")); // only chunks 0 and 1 are sealed
    Path mithril = dir.resolve("mithril");
    assertThrows(
        IOException.class,
        () ->
            FileImmutableDigestCache.rebuild(
                mithril, MAGIC, db, new IncrementalTrioDigester(TINY), 3));
  }
}
