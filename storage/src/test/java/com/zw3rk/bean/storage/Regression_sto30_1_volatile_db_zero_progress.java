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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Path;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * STO30-1: {@code VolatileDb} must fail loudly — not spin forever — when its channel makes no I/O
 * progress. A zero-progress channel wedges the calling thread in an unbounded busy-spin on the
 * pre-fix tree; past the fix the operation throws instead.
 */
final class Regression_sto30_1_volatile_db_zero_progress {

  /** A channel that accepts every call but never moves a byte. */
  private static final class ZeroProgressChannel extends FileChannel {
    @Override
    public int read(ByteBuffer dst, long position) {
      return 0;
    }

    @Override
    public int write(ByteBuffer src, long position) {
      return 0;
    }

    @Override
    public void force(boolean metaData) {}

    @Override
    public int read(ByteBuffer dst) {
      return 0;
    }

    @Override
    public long read(ByteBuffer[] dsts, int offset, int length) {
      return 0;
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

    @Override
    protected void implCloseChannel() {}
  }

  private static void swapChannel(VolatileDb db, FileChannel replacement) throws Exception {
    Field channel = VolatileDb.class.getDeclaredField("channel");
    channel.setAccessible(true);
    channel.set(db, replacement);
  }

  /**
   * Run {@code work} bounded: post-fix it finishes fast with the expected failure; pre-fix it never
   * finishes (the unbounded spin), which surfaces as a test failure instead of a wedged farm
   * worker.
   */
  private static Throwable boundedFailure(Runnable work) throws Exception {
    try (var exec = Executors.newSingleThreadExecutor()) {
      Future<?> done = exec.submit(work);
      try {
        done.get(30, TimeUnit.SECONDS);
        return null;
      } catch (ExecutionException e) {
        return e.getCause();
      } catch (TimeoutException e) {
        done.cancel(true);
        fail("operation never finished: the thread spins forever on a zero-progress channel");
        return null;
      }
    }
  }

  @Test
  void zeroProgressWriteFailsInsteadOfSpinning(@TempDir Path dir) throws Exception {
    try (VolatileDb db = new VolatileDb(dir.resolve("v.dat"))) {
      swapChannel(db, new ZeroProgressChannel());
      Throwable thrown = boundedFailure(() -> db.put(1L, new byte[] {0x01}));
      assertInstanceOf(
          StorageException.class, thrown, "a wedged write must fail loudly, not spin forever");
      assertInstanceOf(
          IOException.class, thrown.getCause(), "the root cause is the no-progress channel");
    }
  }

  @Test
  void zeroProgressReadFailsInsteadOfSpinning(@TempDir Path dir) throws Exception {
    byte[] block = new byte[] {0x01, 0x02, 0x03};
    VolatileDb db = new VolatileDb(dir.resolve("v.dat"));
    try {
      assertTrue(db.put(7L, block), "setup: block stored on the live channel");
      swapChannel(db, new ZeroProgressChannel());
      Throwable thrown = boundedFailure(() -> db.get(7L));
      assertInstanceOf(
          StorageException.class, thrown, "a wedged read must fail loudly, not spin forever");
      assertInstanceOf(
          IOException.class, thrown.getCause(), "the root cause is the no-progress channel");
    } finally {
      // The swapped-in stub owns nothing; closing must not touch the real file handle.
      // VolatileDb.close is synchronized + idempotent over its (replaced) channel: safe.
      try {
        db.close();
      } catch (RuntimeException ignored) {
        // Best effort: the channel field no longer points at a real file.
      }
    }
  }

  @Test
  void liveChannelStillRoundTrips(@TempDir Path dir) {
    byte[] block = new byte[] {0x01, 0x02, 0x03};
    try (VolatileDb db = new VolatileDb(dir.resolve("v.dat"))) {
      assertTrue(db.put(7L, block));
      assertTrue(db.get(7L).isPresent());
      assertArrayEquals(block, db.get(7L).get(), "the guard changes nothing on a live channel");
    }
  }
}
