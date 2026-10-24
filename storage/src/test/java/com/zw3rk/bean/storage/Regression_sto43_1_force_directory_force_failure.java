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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * STO43-1: {@link ImmutableDb#forceDirectory} must swallow only the directory-channel <em>open</em>
 * failure (filesystems that cannot open a directory as a channel) while propagating an operational
 * {@code force(true)} failure after a successful open.
 */
final class Regression_sto43_1_force_directory_force_failure {

  /** A channel whose {@code force} always fails, so the caller's handling is observable. */
  private static final class FailingForceChannel extends FileChannel {
    private final IOException failure;
    final AtomicBoolean forceCalled = new AtomicBoolean();

    FailingForceChannel(IOException failure) {
      this.failure = failure;
    }

    @Override
    public void force(boolean metaData) throws IOException {
      forceCalled.set(true);
      throw failure;
    }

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

    @Override
    protected void implCloseChannel() {}
  }

  @Test
  void forceFailureSurfacesInsteadOfBeingSwallowed() {
    IOException failure = new IOException("simulated fsync failure");
    FailingForceChannel channel = new FailingForceChannel(failure);
    IOException thrown = assertThrows(IOException.class, () -> ImmutableDb.forceChannel(channel));
    assertSame(failure, thrown, "the operational force failure must surface to the caller");
  }

  @Test
  void openUnsupportedStaysSwallowed(@TempDir Path tmp) throws Exception {
    // A missing directory cannot be opened as a channel: the pre-existing "where supported"
    // posture swallows that, and must keep doing so.
    Method forceDirectory = ImmutableDb.class.getDeclaredMethod("forceDirectory", Path.class);
    forceDirectory.setAccessible(true);
    Path missing = tmp.resolve("no-such-dir");
    assertDoesNotThrow(
        () -> {
          try {
            forceDirectory.invoke(null, missing);
          } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
          }
        },
        "an un-openable directory must stay a silent no-op");
  }
}
