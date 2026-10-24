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
package com.zw3rk.bean.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * STO44-1: {@code EbTxStore} prune must publish the rewritten snapshot <em>before</em> closing the
 * superseded channel, and must never leave the old unlinked channel authoritative when the
 * post-rename reopen fails.
 */
final class Regression_sto44_1_prune_snapshot_before_close {

  private static final byte[] EB_A = filled(32, 0xE1);
  private static final byte[] EB_B = filled(32, 0xE2);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** Read the live snapshot's channel out of the store. */
  private static FileChannel snapshotChannel(EbTxStore store) throws Exception {
    Field snapshot = EbTxStore.class.getDeclaredField("snapshot");
    snapshot.setAccessible(true);
    Object snap = snapshot.get(store);
    Method channel = snap.getClass().getDeclaredMethod("channel");
    channel.setAccessible(true);
    return (FileChannel) channel.invoke(snap);
  }

  /** A channel whose close always fails, so quiet-close handling is observable. */
  private static final class CloseFailingChannel extends FileChannel {
    private final IOException failure;

    CloseFailingChannel(IOException failure) {
      this.failure = failure;
    }

    @Override
    protected void implCloseChannel() throws IOException {
      throw failure;
    }

    @Override
    public void force(boolean metaData) {}

    @Override
    public int read(ByteBuffer dst) {
      return -1;
    }

    @Override
    public long read(ByteBuffer[] dsts, int offset, int length) {
      return -1;
    }

    @Override
    public int read(ByteBuffer dst, long position) {
      return -1;
    }

    @Override
    public int write(ByteBuffer src) {
      return 0;
    }

    @Override
    public long write(ByteBuffer[] srcs, int offset, int length) {
      return 0;
    }

    @Override
    public int write(ByteBuffer src, long position) {
      return 0;
    }

    @Override
    public long position() {
      return 0;
    }

    @Override
    public FileChannel position(long newPosition) {
      return this;
    }

    @Override
    public long size() {
      return 0;
    }

    @Override
    public FileChannel truncate(long size) {
      return this;
    }

    @Override
    public long transferTo(
        long position, long count, java.nio.channels.WritableByteChannel target) {
      return 0;
    }

    @Override
    public long transferFrom(java.nio.channels.ReadableByteChannel src, long position, long count) {
      return 0;
    }

    @Override
    public MappedByteBuffer map(MapMode mode, long position, long size) {
      throw new UnsupportedOperationException();
    }

    @Override
    public FileLock lock(long position, long size, boolean shared) {
      throw new UnsupportedOperationException();
    }

    @Override
    public FileLock tryLock(long position, long size, boolean shared) {
      throw new UnsupportedOperationException();
    }
  }

  @Test
  void pruneRepublishesBeforeClosingAndKeepsDataLive(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("eb-txs");
    byte[] a = filled(40, 0xAB);
    byte[] b = filled(7, 0xCD);
    try (EbTxStore w = new EbTxStore(store)) {
      w.put(100L, EB_A, List.of(a));
      w.put(250L, EB_B, List.of(b));
      FileChannel before = snapshotChannel(w);
      assertTrue(before.isOpen(), "pre-prune channel is live");

      assertEquals(1L, w.pruneBelow(200L), "exactly the sub-horizon record is pruned");

      FileChannel after = snapshotChannel(w);
      assertNotSame(before, after, "prune republishes a rewritten snapshot");
      assertTrue(after.isOpen(), "the republished snapshot channel is live and authoritative");
      assertFalse(before.isOpen(), "the superseded channel is closed, never authoritative again");

      assertTrue(w.get(100L, EB_A).isEmpty(), "the pruned record is gone");
      assertTrue(w.get(250L, EB_B).isPresent(), "the survivor is still served");
      assertArrayEquals(b, w.get(250L, EB_B).get().get(0), "survivor bytes intact");

      // Later puts land in the live file, not on the unlinked inode.
      byte[] c = filled(9, 0xEE);
      w.put(300L, EB_A, List.of(c));
      assertArrayEquals(c, w.get(300L, EB_A).get().get(0));
    }
    // A restart serves the compacted file: the survivor and the post-prune put.
    try (EbTxStore r = new EbTxStore(store)) {
      assertTrue(r.get(100L, EB_A).isEmpty());
      assertArrayEquals(b, r.get(250L, EB_B).get().get(0));
    }
  }

  @Test
  void closeFailureStaysQuiet() {
    FileChannel failing = new CloseFailingChannel(new IOException("simulated close failure"));
    assertDoesNotThrow(
        () -> EbTxStore.closeQuietly(failing),
        "a close failure on the superseded channel must not fail the prune");
  }
}
