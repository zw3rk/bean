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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (E43): {@code Segment.close()} of a writable segment whose shared channel an
 * interrupted reader already closed must complete, and must not poison durability.
 *
 * <p><b>The defect.</b> {@code close()} forces a writable segment's channel. A reader interrupted
 * mid-read closes that shared channel ({@code ClosedByInterruptException}); the later {@code
 * force(true)} then threw {@code ClosedChannelException}, which was treated as an fsync failure
 * (S-IMM-FSYNCERR poison) and rethrown, failing the whole store close.
 *
 * <p><b>Determinism.</b> A thread whose interrupt flag is already set makes its first channel
 * operation close the channel, with no timing window. The negative test installs a channel whose
 * {@code force} raises a plain {@link IOException} on a real file, to prove a genuine force failure
 * still poisons and rethrows.
 */
final class Regression_segment_close_tolerates_a_channel_closed_under_it {

  private static final byte[] HASH = new byte[32];

  private static Segment segmentWithOneRecord(Path dir) {
    Segment s = new Segment(0, dir.resolve("seg-0"));
    s.append(0, 10, HASH, new byte[] {1}, new byte[] {2, 3, 4});
    return s;
  }

  private static FileChannel channelOf(Segment s) throws Exception {
    return (FileChannel) field().get(s);
  }

  private static Field field() throws Exception {
    Field f = Segment.class.getDeclaredField("channel");
    f.setAccessible(true);
    return f;
  }

  /** Read on a thread whose interrupt flag is set: the JDK closes the shared channel under us. */
  private static void interruptedReadClosesChannel(Segment s) throws Exception {
    AtomicReference<Throwable> thrown = new AtomicReference<>();
    Thread t =
        new Thread(
            () -> {
              Thread.currentThread().interrupt();
              try {
                // Segment.read clears the flag itself, so interrupt the raw shared channel as a reader
                // that was interrupted inside a pread does.
                channelOf(s).read(ByteBuffer.allocate(1), 0);
              } catch (Throwable e) {
                thrown.set(e); // expected: ClosedByInterruptException
              }
            });
    t.start();
    t.join();
    assertTrue(
        thrown.get() instanceof java.nio.channels.ClosedByInterruptException,
        "precondition: the interrupt closed it, was: " + thrown.get());
    assertFalse(channelOf(s).isOpen(), "precondition: the reader's interrupt closed the channel");
  }

  /** A real channel on a real file whose force fails with a non-closed-channel IOException. */
  private static final class FailingForceChannel extends FileChannel {
    private final FileChannel d;

    FailingForceChannel(FileChannel d) {
      this.d = d;
    }

    @Override
    public void force(boolean metaData) throws IOException {
      throw new IOException("injected EIO on force");
    }

    @Override
    public int read(ByteBuffer dst) throws IOException {
      return d.read(dst);
    }

    @Override
    public long read(ByteBuffer[] dsts, int offset, int length) throws IOException {
      return d.read(dsts, offset, length);
    }

    @Override
    public int write(ByteBuffer src) throws IOException {
      return d.write(src);
    }

    @Override
    public long write(ByteBuffer[] srcs, int offset, int length) throws IOException {
      return d.write(srcs, offset, length);
    }

    @Override
    public long position() throws IOException {
      return d.position();
    }

    @Override
    public FileChannel position(long p) throws IOException {
      d.position(p);
      return this;
    }

    @Override
    public long size() throws IOException {
      return d.size();
    }

    @Override
    public FileChannel truncate(long size) throws IOException {
      d.truncate(size);
      return this;
    }

    @Override
    public long transferTo(long position, long count, WritableByteChannel target)
        throws IOException {
      return d.transferTo(position, count, target);
    }

    @Override
    public long transferFrom(ReadableByteChannel src, long position, long count)
        throws IOException {
      return d.transferFrom(src, position, count);
    }

    @Override
    public int read(ByteBuffer dst, long position) throws IOException {
      return d.read(dst, position);
    }

    @Override
    public int write(ByteBuffer src, long position) throws IOException {
      return d.write(src, position);
    }

    @Override
    public MappedByteBuffer map(MapMode mode, long position, long size) throws IOException {
      return d.map(mode, position, size);
    }

    @Override
    public FileLock lock(long position, long size, boolean shared) throws IOException {
      return d.lock(position, size, shared);
    }

    @Override
    public FileLock tryLock(long position, long size, boolean shared) throws IOException {
      return d.tryLock(position, size, shared);
    }

    @Override
    protected void implCloseChannel() throws IOException {
      d.close();
    }
  }

  /** Regression: fails against the old behaviour (ClosedChannelException poisoned + rethrown). */
  @Test
  void closeCompletesAndDoesNotPoisonWhenTheChannelWasClosedUnderIt(@TempDir Path dir)
      throws Exception {
    Segment s = segmentWithOneRecord(dir);
    interruptedReadClosesChannel(s);

    assertDoesNotThrow(s::close, "a closed descriptor is a skipped force, not a failed one");

    // Not poisoned: a later durability request is not refused as an unrecoverable fsync failure.
    assertDoesNotThrow(() -> s.sync(), "durability must not be poisoned by a closed channel");
  }

  /** Negative: a genuine force failure (not a closed channel) still poisons and rethrows. */
  @Test
  void aRealForceFailureStillPoisonsAndRethrows(@TempDir Path dir) throws Exception {
    Segment s = segmentWithOneRecord(dir);
    FileChannel real = channelOf(s);
    field().set(s, new FailingForceChannel(real));

    // close() wraps the rethrown IOException in a StorageException; the cause is the force failure.
    StorageException failure = assertThrows(StorageException.class, s::close);
    assertEquals("injected EIO on force", failure.getCause().getMessage());
    assertFalse(failure.getCause() instanceof ClosedChannelException);

    StorageException refused = assertThrows(StorageException.class, s::sync);
    assertTrue(
        refused.getMessage().contains("unrecoverable fsync failure"),
        "poisoned, was: " + refused.getMessage());
  }

  /** Positive: a normal close forces and closes the channel cleanly. */
  @Test
  void aNormalCloseForcesAndClosesCleanly(@TempDir Path dir) throws Exception {
    Segment s = segmentWithOneRecord(dir);
    FileChannel c = channelOf(s);
    assertTrue(c.isOpen());

    assertDoesNotThrow(s::close);

    assertFalse(c.isOpen(), "the channel is closed");
    assertDoesNotThrow(() -> s.sync(), "and durability is intact");
  }
}
