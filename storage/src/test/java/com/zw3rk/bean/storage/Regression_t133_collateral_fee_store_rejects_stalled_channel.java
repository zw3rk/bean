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

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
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
 * T133: a zero-progress channel must surface a loud failure instead of hanging the writer or the
 * scan — a stalled {@code write} throws instead of spinning, and a stalled {@code read} throws
 * after a bounded number of idle passes instead of looping forever.
 */
final class Regression_t133_collateral_fee_store_rejects_stalled_channel {

  /** Delegates everything except the positional write/read, which report zero progress. */
  private static final class ZeroProgressChannel extends FileChannel {
    private final FileChannel delegate;

    ZeroProgressChannel(FileChannel delegate) {
      this.delegate = delegate;
    }

    @Override
    public int read(ByteBuffer dst) throws IOException {
      return delegate.read(dst);
    }

    @Override
    public long read(ByteBuffer[] dsts, int offset, int length) throws IOException {
      return delegate.read(dsts, offset, length);
    }

    @Override
    public int write(ByteBuffer src) throws IOException {
      return delegate.write(src);
    }

    @Override
    public long write(ByteBuffer[] srcs, int offset, int length) throws IOException {
      return delegate.write(srcs, offset, length);
    }

    @Override
    public long position() throws IOException {
      return delegate.position();
    }

    @Override
    public FileChannel position(long newPosition) throws IOException {
      delegate.position(newPosition);
      return this;
    }

    @Override
    public long size() throws IOException {
      return delegate.size();
    }

    @Override
    public FileChannel truncate(long size) throws IOException {
      delegate.truncate(size);
      return this;
    }

    @Override
    public void force(boolean metaData) throws IOException {
      delegate.force(metaData);
    }

    @Override
    public long transferTo(long position, long count, java.nio.channels.WritableByteChannel target)
        throws IOException {
      return delegate.transferTo(position, count, target);
    }

    @Override
    public long transferFrom(java.nio.channels.ReadableByteChannel src, long position, long count)
        throws IOException {
      return delegate.transferFrom(src, position, count);
    }

    @Override
    public int read(ByteBuffer dst, long position) {
      return 0;
    }

    @Override
    public int write(ByteBuffer src, long position) {
      return 0;
    }

    @Override
    public MappedByteBuffer map(MapMode mode, long position, long size) throws IOException {
      return delegate.map(mode, position, size);
    }

    @Override
    public FileLock lock(long position, long size, boolean shared) throws IOException {
      return delegate.lock(position, size, shared);
    }

    @Override
    public FileLock tryLock(long position, long size, boolean shared) throws IOException {
      return delegate.tryLock(position, size, shared);
    }

    @Override
    protected void implCloseChannel() throws IOException {
      delegate.close();
    }
  }

  private static void swapChannel(CollateralFeeStore store, FileChannel replacement)
      throws Exception {
    Field channel = CollateralFeeStore.class.getDeclaredField("channel");
    channel.setAccessible(true);
    channel.set(store, replacement);
  }

  private static byte[] hash(int seed) {
    byte[] bytes = new byte[32];
    Arrays.fill(bytes, (byte) seed);
    return bytes;
  }

  @Test
  void stalledWriteFailsLoudly(@TempDir Path dir) throws Exception {
    try (CollateralFeeStore store = CollateralFeeStore.open(dir)) {
      Field channel = CollateralFeeStore.class.getDeclaredField("channel");
      channel.setAccessible(true);
      swapChannel(store, new ZeroProgressChannel((FileChannel) channel.get(store)));
      StorageException e =
          assertThrows(
              StorageException.class,
              () ->
                  store.record(
                      100L, hash(1), List.of(new CollateralFeeStore.Fee(hash(2), 5_000_000L))));
      Throwable cause = e;
      boolean shortWrite = false;
      while (cause != null) {
        if (cause instanceof IOException io
            && io.getMessage() != null
            && io.getMessage().contains("short write")) {
          shortWrite = true;
          break;
        }
        cause = cause.getCause();
      }
      assertTrue(shortWrite, "expected a short-write IOException in the chain, got: " + e);
    }
  }

  @Test
  void stalledScanFailsLoudly(@TempDir Path dir) throws Exception {
    try (CollateralFeeStore store = CollateralFeeStore.open(dir)) {
      store.record(100L, hash(1), List.of(new CollateralFeeStore.Fee(hash(2), 5_000_000L)));
      Field channel = CollateralFeeStore.class.getDeclaredField("channel");
      channel.setAccessible(true);
      swapChannel(store, new ZeroProgressChannel((FileChannel) channel.get(store)));
      Method scanTail = CollateralFeeStore.class.getDeclaredMethod("scanTail");
      scanTail.setAccessible(true);
      try {
        scanTail.invoke(store);
        throw new AssertionError("stalled scan must throw");
      } catch (InvocationTargetException e) {
        assertTrue(
            e.getCause() instanceof IOException, "expected IOException, got: " + e.getCause());
        assertTrue(
            e.getCause().getMessage().contains("stalled read"),
            "got: " + e.getCause().getMessage());
      }
    }
  }
}
