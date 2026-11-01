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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * magic-164, 2026-11-01 07:06:12Z (slot 1235170) and 09:31:23Z (slot 1243882): the Leios producer
 * exited 70 twice with {@code FATAL [node-wide] thread Leios EB tx-body persist died:
 * StorageException: appending EB tx bodies ... <- ClosedByInterruptException}, each time costing ~3
 * min of downtime and at least one led slot.
 *
 * <p>The chain: several closure-fetch attempts race ({@code LeiosClosureSources.race}); one wins
 * and {@code Attempt.cancel()} interrupts the others' virtual threads. A loser that had already
 * received the closure was depositing it ({@code LeiosEbFollower.pullClosure → LeiosRelayStore
 * .depositTxs → LeiosBootWiring ebPersist → EbTxStore.putIfAbsent → put → append}) and was inside
 * {@code FileChannel.write} on its own thread. A {@link FileChannel} is an {@code
 * InterruptibleChannel}, so the interrupt closed the store's shared channel and the write threw
 * {@code ClosedByInterruptException}; the storage failure is node-wide by policy (WS81), so the
 * node exited. Parking the flag on entry did not help: the interrupt arrived after it was parked.
 *
 * <p>The fix runs every channel operation on threads the store owns and never interrupts; callers
 * wait uninterruptibly and get their interrupt back afterwards. Chosen semantics: an interrupted
 * {@code put} <b>completes</b> — the record is written, fsynced and indexed, exactly as an
 * uninterrupted one — and the caller's interrupt flag is set when it returns.
 *
 * <p>The discriminating assertion is that the store's channel is never closed and never replaced:
 * before the fix the interrupt closed it (and the heal, when it engaged, replaced it).
 */
final class Regression_eb_tx_store_interrupt_does_not_close_channel {

  private static final byte[] EB_A = filled(32, 0xA1);
  private static final byte[] EB_B = filled(32, 0xB2);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  // ---- reflection seams (the same ones the neighbouring EbTxStore regressions use) -------------

  private static Field snapshotField() throws Exception {
    Field f = EbTxStore.class.getDeclaredField("snapshot");
    f.setAccessible(true);
    return f;
  }

  private static Object snapshot(EbTxStore store) throws Exception {
    return snapshotField().get(store);
  }

  private static FileChannel channelOf(Object snapshot) throws Exception {
    Method m = snapshot.getClass().getDeclaredMethod("channel");
    m.setAccessible(true);
    return (FileChannel) m.invoke(snapshot);
  }

  /** Swap the live channel for {@code wrapper} (same index), returning the new snapshot. */
  private static Object install(EbTxStore store, FileChannel wrapper) throws Exception {
    Object snap = snapshot(store);
    Method idx = snap.getClass().getDeclaredMethod("index");
    idx.setAccessible(true);
    Constructor<?> ctor =
        snap.getClass().getDeclaredConstructor(FileChannel.class, ConcurrentHashMap.class);
    ctor.setAccessible(true);
    Object replaced = ctor.newInstance(wrapper, idx.invoke(snap));
    snapshotField().set(store, replaced);
    return replaced;
  }

  /**
   * A delegating channel that behaves like the JDK's for interrupts: each positional read/write
   * runs between {@link #begin()} and {@link #end(boolean)}, so interrupting the thread inside it
   * closes this channel and throws {@code ClosedByInterruptException}, exactly as {@code
   * FileChannelImpl} does. One write (or read) can be held at a gate so a test can interrupt the
   * caller while the I/O is provably in flight; a write can be made to fail like a broken disk.
   */
  private static final class GatedChannel extends FileChannel {
    private final FileChannel real;
    final AtomicBoolean gateNextWrite = new AtomicBoolean();
    final AtomicBoolean gateNextRead = new AtomicBoolean();
    final CountDownLatch entered = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    volatile IOException failWrites;
    final List<String> ioThreads = java.util.Collections.synchronizedList(new ArrayList<>());

    GatedChannel(FileChannel real) {
      this.real = real;
    }

    private void gate(AtomicBoolean which) {
      if (!which.compareAndSet(true, false)) {
        return;
      }
      entered.countDown();
      boolean interrupted = false;
      while (true) {
        try {
          release.await();
          break;
        } catch (InterruptedException e) {
          interrupted = true; // begin() already turned the interrupt into a close
        }
      }
      if (interrupted) {
        Thread.currentThread().interrupt(); // so end() reports it, as the JDK does
      }
    }

    @Override
    public int write(ByteBuffer src, long position) throws IOException {
      ioThreads.add(Thread.currentThread().getName());
      boolean completed = false;
      try {
        begin();
        gate(gateNextWrite);
        IOException fail = failWrites;
        if (fail != null) {
          throw fail;
        }
        int n = real.write(src, position);
        completed = n > 0;
        return n;
      } finally {
        end(completed);
      }
    }

    @Override
    public int read(ByteBuffer dst, long position) throws IOException {
      ioThreads.add(Thread.currentThread().getName());
      boolean completed = false;
      try {
        begin();
        gate(gateNextRead);
        int n = real.read(dst, position);
        completed = n > 0;
        return n;
      } finally {
        end(completed);
      }
    }

    @Override
    public void force(boolean metaData) throws IOException {
      ioThreads.add(Thread.currentThread().getName());
      boolean completed = false;
      try {
        begin();
        real.force(metaData);
        completed = true;
      } finally {
        end(completed);
      }
    }

    @Override
    public int read(ByteBuffer dst) throws IOException {
      return real.read(dst);
    }

    @Override
    public long read(ByteBuffer[] dsts, int offset, int length) throws IOException {
      return real.read(dsts, offset, length);
    }

    @Override
    public int write(ByteBuffer src) throws IOException {
      return real.write(src);
    }

    @Override
    public long write(ByteBuffer[] srcs, int offset, int length) throws IOException {
      return real.write(srcs, offset, length);
    }

    @Override
    public long position() throws IOException {
      return real.position();
    }

    @Override
    public FileChannel position(long newPosition) throws IOException {
      return real.position(newPosition);
    }

    @Override
    public long size() throws IOException {
      return real.size();
    }

    @Override
    public FileChannel truncate(long size) throws IOException {
      return real.truncate(size);
    }

    @Override
    public long transferTo(long position, long count, WritableByteChannel target)
        throws IOException {
      return real.transferTo(position, count, target);
    }

    @Override
    public long transferFrom(ReadableByteChannel src, long position, long count)
        throws IOException {
      return real.transferFrom(src, position, count);
    }

    @Override
    public MappedByteBuffer map(MapMode mode, long position, long size) throws IOException {
      return real.map(mode, position, size);
    }

    @Override
    public FileLock lock(long position, long size, boolean shared) throws IOException {
      return real.lock(position, size, shared);
    }

    @Override
    public FileLock tryLock(long position, long size, boolean shared) throws IOException {
      return real.tryLock(position, size, shared);
    }

    @Override
    protected void implCloseChannel() throws IOException {
      real.close();
    }
  }

  /** What a racing caller saw: its exception (if any) and its interrupt flag on return. */
  private record CallerOutcome(Throwable failure, boolean interruptedAfter) {}

  // ---- the live failure: a concurrent interrupt while the write is in flight ------------------

  /**
   * (-) The live sequence, made deterministic: a virtual thread is inside {@code put}'s write (held
   * at the gate) when another thread interrupts it, as {@code Attempt.cancel()} does. The store's
   * channel must stay open and in place, the record must land, and the caller must come back with
   * its interrupt flag set and no exception.
   */
  @Test
  @DisplayName("(-) an interrupt during put's write neither closes the channel nor fails the put")
  void anInterruptDuringTheWriteDoesNotCloseTheChannel(@TempDir Path dir) throws Exception {
    try (EbTxStore store = new EbTxStore(dir)) {
      store.put(1L, EB_A, List.of(new byte[] {1}));
      GatedChannel gated = new GatedChannel(channelOf(snapshot(store)));
      Object installed = install(store, gated);
      gated.gateNextWrite.set(true);

      byte[] body = filled(4096, 0x5A);
      AtomicReference<CallerOutcome> outcome = new AtomicReference<>();
      Thread racer =
          Thread.ofVirtual()
              .name("leios-closure-race-1243882-loser")
              .start(
                  () -> {
                    Throwable failure = null;
                    try {
                      store.putIfAbsent(1_243_882L, EB_B, List.of(body));
                    } catch (Throwable t) {
                      failure = t;
                    }
                    outcome.set(new CallerOutcome(failure, Thread.currentThread().isInterrupted()));
                  });
      assertTrue(gated.entered.await(10, TimeUnit.SECONDS), "the write reached the gate");
      racer.interrupt(); // the race's cancel() of a loser
      assertTrue(racer.isAlive(), "the put waits for its write; the interrupt does not abort it");
      gated.release.countDown();
      racer.join(TimeUnit.SECONDS.toMillis(10));
      assertFalse(racer.isAlive(), "the put completed");

      CallerOutcome seen = outcome.get();
      assertNull(seen.failure(), "no exception escapes an interrupted put: " + seen.failure());
      assertTrue(seen.interruptedAfter(), "the caller's interrupt is preserved, not swallowed");
      assertTrue(gated.isOpen(), "the interrupt must not close the store's shared channel");
      assertSame(installed, snapshot(store), "no heal was needed: the channel was never closed");
      assertTrue(
          gated.ioThreads.stream().allMatch(n -> n.startsWith("eb-tx-store-io")),
          "every write and fsync ran on the store's own I/O thread: " + gated.ioThreads);

      // Usable from other threads, and the interrupted put's bytes are the bytes on disk.
      Optional<List<byte[]>> got = store.get(1_243_882L, EB_B);
      assertTrue(got.isPresent(), "the interrupted put's record landed");
      assertArrayEquals(body, got.get().get(0));
      store.put(2L, EB_A, List.of(new byte[] {2}));
      assertArrayEquals(new byte[] {2}, store.get(2L, EB_A).orElseThrow().get(0));
    }
    try (EbTxStore reopened = new EbTxStore(dir)) {
      assertEquals(3, reopened.size(), "all three records are durable across a reopen");
      assertTrue(reopened.contains(1_243_882L, EB_B));
    }
  }

  /** (-) The same for a reader: an interrupt during {@code get}'s read leaves the channel alone. */
  @Test
  @DisplayName("(-) an interrupt during get's read neither closes the channel nor fails the read")
  void anInterruptDuringTheReadDoesNotCloseTheChannel(@TempDir Path dir) throws Exception {
    try (EbTxStore store = new EbTxStore(dir)) {
      byte[] body = filled(512, 0x3C);
      store.put(7L, EB_A, List.of(body));
      GatedChannel gated = new GatedChannel(channelOf(snapshot(store)));
      Object installed = install(store, gated);
      gated.gateNextRead.set(true);

      AtomicReference<Optional<List<byte[]>>> read = new AtomicReference<>();
      AtomicReference<CallerOutcome> outcome = new AtomicReference<>();
      Thread reader =
          Thread.ofVirtual()
              .start(
                  () -> {
                    Throwable failure = null;
                    try {
                      read.set(store.get(7L, EB_A));
                    } catch (Throwable t) {
                      failure = t;
                    }
                    outcome.set(new CallerOutcome(failure, Thread.currentThread().isInterrupted()));
                  });
      assertTrue(gated.entered.await(10, TimeUnit.SECONDS), "the read reached the gate");
      reader.interrupt();
      gated.release.countDown();
      reader.join(TimeUnit.SECONDS.toMillis(10));

      assertNull(outcome.get().failure(), "no exception escapes: " + outcome.get().failure());
      assertTrue(outcome.get().interruptedAfter(), "the reader's interrupt is preserved");
      assertArrayEquals(body, read.get().orElseThrow().get(0));
      assertTrue(gated.isOpen(), "the reader's interrupt must not close the shared channel");
      assertSame(installed, snapshot(store), "no heal was needed");
      assertTrue(
          gated.ioThreads.stream().allMatch(n -> n.startsWith("eb-tx-store-read")),
          "reads ran on the store's reader threads: " + gated.ioThreads);
    }
  }

  /** (-) A caller that arrives already interrupted: put and get both work, the flag survives. */
  @Test
  @DisplayName("(-) a caller arriving interrupted writes and reads without touching the channel")
  void aCallerArrivingInterruptedLeavesTheChannelAlone(@TempDir Path dir) throws Exception {
    try (EbTxStore store = new EbTxStore(dir)) {
      store.put(1L, EB_A, List.of(new byte[] {1}));
      Object before = snapshot(store);
      FileChannel channel = channelOf(before);
      Thread.currentThread().interrupt();
      try {
        assertTrue(store.putIfAbsent(5L, EB_B, List.of(new byte[] {5, 5})));
        assertTrue(Thread.currentThread().isInterrupted(), "put preserves the flag");
        assertArrayEquals(new byte[] {5, 5}, store.get(5L, EB_B).orElseThrow().get(0));
        assertTrue(Thread.currentThread().isInterrupted(), "get preserves the flag");
      } finally {
        Thread.interrupted(); // never leak into the next test
      }
      assertTrue(channel.isOpen(), "the channel stayed open");
      assertSame(before, snapshot(store), "and was never replaced");
    }
  }

  /**
   * (-) Hammer: a virtual thread appends while another thread interrupts it as fast as it can.
   * Every record must land intact and the channel must never close or be replaced.
   */
  @Test
  @DisplayName("(-) puts under a storm of interrupts all land; the channel is never replaced")
  void putsUnderAnInterruptStormAllLand(@TempDir Path dir) throws Exception {
    int records = 64;
    try (EbTxStore store = new EbTxStore(dir)) {
      Object before = snapshot(store);
      FileChannel channel = channelOf(before);
      AtomicReference<Throwable> failure = new AtomicReference<>();
      Thread writer =
          Thread.ofVirtual()
              .unstarted(
                  () -> {
                    try {
                      for (int i = 0; i < records; i++) {
                        store.put(i, EB_A, List.of(filled(8192, i)));
                      }
                    } catch (Throwable t) {
                      failure.set(t);
                    }
                  });
      AtomicBoolean stop = new AtomicBoolean();
      Thread storm =
          Thread.ofPlatform()
              .start(
                  () -> {
                    while (!stop.get()) {
                      writer.interrupt();
                      Thread.onSpinWait();
                    }
                  });
      writer.start();
      writer.join(TimeUnit.SECONDS.toMillis(60));
      stop.set(true);
      storm.join();

      assertFalse(writer.isAlive(), "the writer finished");
      assertNull(failure.get(), "no put failed under interrupts: " + failure.get());
      assertTrue(channel.isOpen(), "the channel was never closed");
      assertSame(before, snapshot(store), "and never replaced by a heal");
      for (int i = 0; i < records; i++) {
        assertArrayEquals(filled(8192, i), store.get(i, EB_A).orElseThrow().get(0), "record " + i);
      }
    }
  }

  // ---- real failures stay real ----------------------------------------------------------------

  /**
   * (+) A genuine I/O failure (a broken disk) still surfaces as {@link StorageException} — the
   * node-wide policy for storage failures is unchanged — carrying the real cause and a marker with
   * the caller's stack.
   */
  @Test
  @DisplayName("(+) a genuine write failure still raises StorageException with the real cause")
  void aGenuineWriteFailureStillRaisesStorageException(@TempDir Path dir) throws Exception {
    try (EbTxStore store = new EbTxStore(dir)) {
      store.put(1L, EB_A, List.of(new byte[] {1}));
      long goodLen = store.dataFileLength();
      GatedChannel gated = new GatedChannel(channelOf(snapshot(store)));
      install(store, gated);
      IOException disk = new IOException("simulated disk failure (EIO)");
      gated.failWrites = disk;

      StorageException thrown =
          assertThrows(StorageException.class, () -> store.put(2L, EB_B, List.of(new byte[] {2})));
      assertTrue(
          thrown.getMessage().startsWith("appending EB tx bodies at slot 2"), thrown.getMessage());
      assertSame(disk, thrown.getCause(), "the real I/O cause is carried, not swallowed");
      assertTrue(
          Arrays.stream(disk.getSuppressed())
              .anyMatch(s -> String.valueOf(s.getMessage()).startsWith("EbTxStore call from")),
          "the caller's stack rides along as a suppressed marker");
      assertFalse(Thread.currentThread().isInterrupted(), "no interrupt invented on the caller");
      assertEquals(goodLen, store.dataFileLength(), "the failed record left no bytes behind");
      assertFalse(store.contains(2L, EB_B), "and no index entry");

      gated.failWrites = null; // the disk recovers: the store still works
      store.put(3L, EB_B, List.of(new byte[] {3}));
      assertArrayEquals(new byte[] {3}, store.get(3L, EB_B).orElseThrow().get(0));
    }
  }

  /** (+) A failure on the open path is still a {@link StorageException} from the constructor. */
  @Test
  @DisplayName("(+) a store that cannot open still fails its constructor with StorageException")
  void aStoreThatCannotOpenStillFails(@TempDir Path dir) throws Exception {
    Path notADirectory = dir.resolve("file");
    java.nio.file.Files.writeString(notADirectory, "x");
    StorageException thrown =
        assertThrows(StorageException.class, () -> new EbTxStore(notADirectory));
    assertInstanceOf(IOException.class, thrown.getCause());
  }
}
