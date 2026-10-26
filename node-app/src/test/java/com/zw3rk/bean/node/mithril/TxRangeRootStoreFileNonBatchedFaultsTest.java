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

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * T92/T93 (S8-R6-C1/C2) — the fault-injection seam covers the non-batched path too: every
 * per-append durability step fires in order, and a channel that reports no write progress fails
 * loudly instead of spinning on a stuck offset.
 */
final class TxRangeRootStoreFileNonBatchedFaultsTest {

  private static final int MAGIC = 764824073;
  private static final long LEN = TxRangeRootStore.BLOCK_RANGE_LENGTH;

  /** Records every step; never kills. */
  private static final class Recorder implements TxRangeRootStoreFile.Faults {
    final List<String> names = new ArrayList<>();

    @Override
    public void at(String step) {
      names.add(step);
    }
  }

  @Test
  void nonBatchedAppendAndAppendEmptyFireEveryDurabilityStep(@TempDir Path dir) throws Exception {
    Recorder rec = new Recorder();
    try (TxRangeRootStoreFile s = TxRangeRootStoreFile.open(dir, MAGIC, rec)) {
      s.append(0, rootOf(0));
      s.appendEmpty(LEN);
    }
    assertTrue(
        rec.names.containsAll(
            List.of(
                "data.write",
                "data.force",
                "ckpt.write",
                "ckpt.force",
                "ckpt.rename",
                "ckpt.dirsync",
                "commit.done")),
        "every durability step fires, saw: " + rec.names);
    assertTrue(
        rec.names.indexOf("data.write") < rec.names.indexOf("data.force")
            && rec.names.indexOf("data.force") < rec.names.indexOf("ckpt.write")
            && rec.names.indexOf("ckpt.dirsync") < rec.names.indexOf("commit.done"),
        "record bytes land before the checkpoint that covers them: " + rec.names);
  }

  @Test
  void writeFullyRejectsAZeroReturningChannel() throws Exception {
    Method writeFully =
        TxRangeRootStoreFile.class.getDeclaredMethod(
            "writeFully", FileChannel.class, long.class, byte[].class);
    writeFully.setAccessible(true);
    InvocationTargetException thrown =
        assertThrows(
            InvocationTargetException.class,
            () -> writeFully.invoke(null, new ZeroWriteChannel(), 0, new byte[] {1, 2, 3}));
    assertInstanceOf(IOException.class, thrown.getCause());
    assertTrue(
        thrown.getCause().getMessage().contains("short write"),
        "the failure names the stuck write, was: " + thrown.getCause().getMessage());
  }

  /** A channel that accepts nothing: every positional write reports zero progress. */
  private static final class ZeroWriteChannel extends FileChannel {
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
    public void force(boolean metaData) {}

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
    public java.nio.MappedByteBuffer map(MapMode mode, long position, long size) {
      throw new UnsupportedOperationException();
    }

    @Override
    public java.nio.channels.FileLock lock(long position, long size, boolean shared) {
      throw new UnsupportedOperationException();
    }

    @Override
    public java.nio.channels.FileLock tryLock(long position, long size, boolean shared) {
      throw new UnsupportedOperationException();
    }

    @Override
    protected void implCloseChannel() {}
  }

  private static byte[] rootOf(int window) {
    byte[] r = new byte[window % 5 == 0 ? TxRangeRootStore.RAW_SINGLE_LEAF_SIZE : 32];
    Arrays.fill(r, (byte) (window + 1));
    return r;
  }
}
