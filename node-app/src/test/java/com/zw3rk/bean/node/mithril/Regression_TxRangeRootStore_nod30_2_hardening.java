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
 * NOD30-2: two hardening gaps in {@link TxRangeRootStoreFile} — the checkpoint write must not
 * follow a pre-existing symlink at {@code ctx-ranges.ckpt.tmp}, and {@code rebuildPeaksAt} must
 * fail closed (not zero-pad, not {@code ArrayIndexOutOfBoundsException}) on a corrupt root length.
 */
final class Regression_TxRangeRootStore_nod30_2_hardening {

  private static final int MAGIC = 764824073;

  private static byte[] hash(int fill) {
    byte[] h = new byte[TxRangeRootStore.HASH_SIZE];
    Arrays.fill(h, (byte) fill);
    return h;
  }

  @Test
  void checkpointWriteRefusesTmpSymlinkWithoutTouchingItsTarget(@TempDir Path dir)
      throws Exception {
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, MAGIC)) {
      store.append(0, hash(1));
    }
    Path victim = dir.resolve("victim.bin");
    byte[] victimBytes = new byte[] {0x11, 0x22, 0x33, 0x44};
    Files.write(victim, victimBytes);

    // An attacker-planted symlink where the checkpoint temp file will be.
    Path tmp = dir.resolve("ctx-ranges.ckpt.tmp");
    Files.createSymbolicLink(tmp, victim);

    // The checkpoint rewrite must refuse the link — never write through it onto the victim —
    // and leave the store's in-memory state unadvanced so the exact same append can retry.
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, MAGIC)) {
      assertThrows(
          IOException.class,
          () -> store.append(15, hash(2)),
          "the checkpoint write must refuse the tmp symlink instead of following it");
      assertEquals(15L, store.settledEnd(), "the refused append advances nothing");
      assertArrayEquals(
          victimBytes,
          Files.readAllBytes(victim),
          "the checkpoint write must not follow the tmp symlink onto its target");

      Files.delete(tmp); // the plant removed, the retry writes a genuine temp file
      store.append(15, hash(2));
      assertEquals(30L, store.settledEnd());
    }

    // The store itself is intact: both records survived, and the checkpoint is genuine.
    try (TxRangeRootStoreFile reopened = TxRangeRootStoreFile.open(dir, MAGIC)) {
      assertEquals(30L, reopened.settledEnd());
      assertTrue(Files.exists(dir.resolve("ctx-ranges.ckpt")));
      assertFalse(Files.isSymbolicLink(dir.resolve("ctx-ranges.ckpt")));
    }
  }

  @Test
  void rebuildPeaksAtRejectsCorruptRootLength(@TempDir Path dir) throws Exception {
    Path dataFile = dir.resolve("ctx-ranges.bin");
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, MAGIC)) {
      store.append(0, hash(1));
      store.append(15, hash(2));

      // Corrupt the first record's root-length byte on disk (32 -> 200): neither a valid
      // length nor in-bounds for the committed data.
      try (FileChannel ch = FileChannel.open(dataFile, StandardOpenOption.WRITE)) {
        ch.write(ByteBuffer.wrap(new byte[] {(byte) 200}), TxRangeRootStore.HEADER_SIZE + 8);
      }

      IllegalStateException e =
          assertThrows(
              IllegalStateException.class,
              () -> store.rebuildPeaksAt(Long.MAX_VALUE),
              "a corrupt root length must fail closed, not zero-pad into garbage peaks");
      assertTrue(e.getMessage().contains("root length"), e.getMessage());
    }
  }

  @Test
  void rebuildPeaksAtRejectsRootOverrunningCommittedData(@TempDir Path dir) throws Exception {
    Path dataFile = dir.resolve("ctx-ranges.bin");
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, MAGIC)) {
      store.append(0, hash(1));

      // A "valid" 64-byte length on a 32-byte record: the root overruns the committed data.
      try (FileChannel ch = FileChannel.open(dataFile, StandardOpenOption.WRITE)) {
        ch.write(ByteBuffer.wrap(new byte[] {(byte) 64}), TxRangeRootStore.HEADER_SIZE + 8);
      }

      IllegalStateException e =
          assertThrows(
              IllegalStateException.class,
              () -> store.rebuildPeaksAt(Long.MAX_VALUE),
              "a root overrunning the committed bytes must fail closed, not zero-pad");
      assertTrue(e.getMessage().contains("overruns"), e.getMessage());
    }
  }
}
