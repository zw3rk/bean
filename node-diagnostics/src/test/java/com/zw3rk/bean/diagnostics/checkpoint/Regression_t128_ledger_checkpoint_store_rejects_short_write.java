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

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * T128: both channel-write loops of {@code LedgerCheckpointStore} must refuse a short or
 * zero-progress write instead of spinning (or silently emitting a truncated file).
 */
final class Regression_t128_ledger_checkpoint_store_rejects_short_write {

  /** A channel whose writes report zero progress without consuming anything. */
  private static final class ZeroProgressChannel extends FileChannel {
    @Override
    public int read(ByteBuffer dst) {
      return -1;
    }

    @Override
    public long read(ByteBuffer[] dsts, int offset, int length) {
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
    public int read(ByteBuffer dst, long position) {
      return -1;
    }

    @Override
    public int write(ByteBuffer src, long position) {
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

    @Override
    protected void implCloseChannel() {}
  }

  private static void writeStreaming(FileChannel ch, LedgerCheckpoint checkpoint, byte[] head)
      throws Throwable {
    Method m =
        LedgerCheckpointStore.class.getDeclaredMethod(
            "writeStreaming",
            FileChannel.class,
            LedgerCheckpoint.class,
            byte[].class,
            LedgerCheckpointStore.ChunkHook.class);
    m.setAccessible(true);
    try {
      m.invoke(null, ch, checkpoint, head, (LedgerCheckpointStore.ChunkHook) offset -> {});
    } catch (InvocationTargetException e) {
      throw e.getCause();
    }
  }

  @Test
  void zeroProgressWriteFailsInsteadOfSpinning() {
    byte[] hash = new byte[32];
    Arrays.fill(hash, (byte) 7);
    LedgerCheckpoint cp = new LedgerCheckpoint(Point.at(1000L, hash), new byte[8], new byte[8]);
    IOException e =
        assertThrows(
            IOException.class,
            () -> writeStreaming(new ZeroProgressChannel(), cp, new byte[] {1, 2, 3}));
    assertTrue(e.getMessage().contains("short write"), "got: " + e.getMessage());
  }
}
