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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** WS44: the durable per-block collateral-fee record — crash-safe, idempotent, keyed by hash. */
final class CollateralFeeStoreTest {

  private static byte[] filled(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }

  @Test
  void aRecordSurvivesAReopen(@TempDir Path dir) {
    try (CollateralFeeStore s = CollateralFeeStore.open(dir)) {
      s.record(
          133476231L,
          filled(0xB1),
          List.of(
              new CollateralFeeStore.Fee(filled(0x01), 4_441_796L),
              new CollateralFeeStore.Fee(filled(0x02), 12_633_592L)));
      assertEquals(OptionalLong.of(4_441_796L), s.fee(filled(0xB1), filled(0x01)));
    }
    try (CollateralFeeStore s = CollateralFeeStore.open(dir)) {
      assertEquals(OptionalLong.of(4_441_796L), s.fee(filled(0xB1), filled(0x01)));
      assertEquals(OptionalLong.of(12_633_592L), s.fee(filled(0xB1), filled(0x02)));
      assertEquals(OptionalLong.empty(), s.fee(filled(0xB1), filled(0x03)), "unknown tx");
      assertEquals(OptionalLong.empty(), s.fee(filled(0xB2), filled(0x01)), "unknown block");
      assertEquals(1, s.blockCount());
    }
  }

  @Test
  void theSameBlockHashOnAnotherForkNeverCollidesBecauseTheKeyIsTheHash(@TempDir Path dir) {
    try (CollateralFeeStore s = CollateralFeeStore.open(dir)) {
      s.record(10L, filled(0xA1), List.of(new CollateralFeeStore.Fee(filled(0x01), 5L)));
      s.record(10L, filled(0xA2), List.of(new CollateralFeeStore.Fee(filled(0x01), 7L)));
      assertEquals(OptionalLong.of(5L), s.fee(filled(0xA1), filled(0x01)));
      assertEquals(OptionalLong.of(7L), s.fee(filled(0xA2), filled(0x01)));
    }
  }

  @Test
  void reRecordingTheSameBlockIsANoOpOnDisk(@TempDir Path dir) throws Exception {
    try (CollateralFeeStore s = CollateralFeeStore.open(dir)) {
      List<CollateralFeeStore.Fee> fees = List.of(new CollateralFeeStore.Fee(filled(0x01), 5L));
      s.record(10L, filled(0xA1), fees);
      long size = Files.size(dir.resolve(CollateralFeeStore.DATA_FILE));
      s.record(10L, filled(0xA1), fees); // a re-applied block after a rollback
      assertEquals(size, Files.size(dir.resolve(CollateralFeeStore.DATA_FILE)));
    }
  }

  @Test
  void aTornTailIsTruncatedAndTheNextAppendLandsCleanly(@TempDir Path dir) throws Exception {
    try (CollateralFeeStore s = CollateralFeeStore.open(dir)) {
      s.record(10L, filled(0xA1), List.of(new CollateralFeeStore.Fee(filled(0x01), 5L)));
    }
    Path data = dir.resolve(CollateralFeeStore.DATA_FILE);
    long good = Files.size(data);
    // A crash mid-append: half a record after the good one.
    Files.write(data, Arrays.copyOf(Files.readAllBytes(data), 40), StandardOpenOption.APPEND);
    try (CollateralFeeStore s = CollateralFeeStore.open(dir)) {
      assertEquals(good, Files.size(data), "the torn tail is truncated at open");
      assertEquals(OptionalLong.of(5L), s.fee(filled(0xA1), filled(0x01)));
      s.record(11L, filled(0xA2), List.of(new CollateralFeeStore.Fee(filled(0x02), 6L)));
    }
    try (CollateralFeeStore s = CollateralFeeStore.open(dir)) {
      assertEquals(OptionalLong.of(5L), s.fee(filled(0xA1), filled(0x01)));
      assertEquals(OptionalLong.of(6L), s.fee(filled(0xA2), filled(0x02)));
    }
  }

  @Test
  void aCorruptedRecordStopsTheScanThere(@TempDir Path dir) throws Exception {
    try (CollateralFeeStore s = CollateralFeeStore.open(dir)) {
      s.record(10L, filled(0xA1), List.of(new CollateralFeeStore.Fee(filled(0x01), 5L)));
      s.record(11L, filled(0xA2), List.of(new CollateralFeeStore.Fee(filled(0x02), 6L)));
    }
    Path data = dir.resolve(CollateralFeeStore.DATA_FILE);
    byte[] bytes = Files.readAllBytes(data);
    bytes[bytes.length - 6] ^= 0x01; // flip a fee bit of the second record: its CRC fails
    Files.write(data, bytes);
    try (CollateralFeeStore s = CollateralFeeStore.open(dir)) {
      assertEquals(OptionalLong.of(5L), s.fee(filled(0xA1), filled(0x01)));
      assertEquals(OptionalLong.empty(), s.fee(filled(0xA2), filled(0x02)), "never a wrong fee");
    }
  }

  @Test
  void completenessIsDurableAndOnlySetExplicitly(@TempDir Path dir) {
    try (CollateralFeeStore s = CollateralFeeStore.open(dir)) {
      assertFalse(s.completeFromGenesis(), "a new store claims nothing");
      s.markCompleteFromGenesis();
      assertTrue(s.completeFromGenesis());
    }
    try (CollateralFeeStore s = CollateralFeeStore.open(dir)) {
      assertTrue(s.completeFromGenesis(), "the marker survives a reopen");
    }
  }

  @Test
  void anInMemoryStoreAnswersTheSame() {
    CollateralFeeStore s = CollateralFeeStore.inMemory();
    s.record(10L, filled(0xA1), List.of(new CollateralFeeStore.Fee(filled(0x01), 5L)));
    assertEquals(OptionalLong.of(5L), s.fee(filled(0xA1), filled(0x01)));
    s.markCompleteFromGenesis();
    assertTrue(s.completeFromGenesis());
  }

  @Test
  void recordRejectsNullOrExcessiveFeeCountWithoutTouchingDisk(@TempDir Path dir) {
    try (CollateralFeeStore s = CollateralFeeStore.open(dir)) {
      org.junit.jupiter.api.Assertions.assertThrows(
          NullPointerException.class, () -> s.record(10L, filled(0xA1), null));
      List<CollateralFeeStore.Fee> tooMany =
          java.util.Collections.nCopies(
              (1 << 16) + 1, new CollateralFeeStore.Fee(filled(0x01), 5L));
      org.junit.jupiter.api.Assertions.assertThrows(
          IllegalArgumentException.class, () -> s.record(10L, filled(0xA1), tooMany));
      assertEquals(0, s.blockCount());
    }
  }

  @Test
  void failedForceTruncatesPartialBytesAndPoisonsStore(@TempDir Path dir) throws Exception {
    try (CollateralFeeStore s = CollateralFeeStore.open(dir)) {
      s.record(10L, filled(0xA1), List.of(new CollateralFeeStore.Fee(filled(0x01), 5L)));
      long goodSize = Files.size(dir.resolve(CollateralFeeStore.DATA_FILE));

      java.lang.reflect.Field chField = CollateralFeeStore.class.getDeclaredField("channel");
      chField.setAccessible(true);
      java.nio.channels.FileChannel real = (java.nio.channels.FileChannel) chField.get(s);
      chField.set(s, new FailingForceFileChannel(real));

      org.junit.jupiter.api.Assertions.assertThrows(
          StorageException.class,
          () -> s.record(11L, filled(0xA2), List.of(new CollateralFeeStore.Fee(filled(0x02), 6L))));
      assertEquals(
          goodSize,
          Files.size(dir.resolve(CollateralFeeStore.DATA_FILE)),
          "failed force truncates the un-forced record back to writeOffset");
      assertEquals(OptionalLong.empty(), s.fee(filled(0xA2), filled(0x02)));
      org.junit.jupiter.api.Assertions.assertThrows(
          StorageException.class,
          () -> s.record(12L, filled(0xA3), List.of(new CollateralFeeStore.Fee(filled(0x03), 7L))),
          "poisoned store refuses subsequent appends");
      org.junit.jupiter.api.Assertions.assertThrows(
          StorageException.class,
          s::markCompleteFromGenesis,
          "poisoned store refuses completeness marker");
    }
    try (CollateralFeeStore reopened = CollateralFeeStore.open(dir)) {
      assertEquals(OptionalLong.of(5L), reopened.fee(filled(0xA1), filled(0x01)));
      assertEquals(
          OptionalLong.empty(),
          reopened.fee(filled(0xA2), filled(0x02)),
          "the failed record does not resurrect on reopen");
    }
  }

  private static final class FailingForceFileChannel extends java.nio.channels.FileChannel {
    private final java.nio.channels.FileChannel delegate;
    private boolean failNextForce = true;

    FailingForceFileChannel(java.nio.channels.FileChannel delegate) {
      this.delegate = delegate;
    }

    @Override
    public int read(java.nio.ByteBuffer dst) throws java.io.IOException {
      return delegate.read(dst);
    }

    @Override
    public long read(java.nio.ByteBuffer[] dsts, int offset, int length)
        throws java.io.IOException {
      return delegate.read(dsts, offset, length);
    }

    @Override
    public int write(java.nio.ByteBuffer src) throws java.io.IOException {
      return delegate.write(src);
    }

    @Override
    public long write(java.nio.ByteBuffer[] srcs, int offset, int length)
        throws java.io.IOException {
      return delegate.write(srcs, offset, length);
    }

    @Override
    public long position() throws java.io.IOException {
      return delegate.position();
    }

    @Override
    public java.nio.channels.FileChannel position(long newPosition) throws java.io.IOException {
      return delegate.position(newPosition);
    }

    @Override
    public long size() throws java.io.IOException {
      return delegate.size();
    }

    @Override
    public java.nio.channels.FileChannel truncate(long size) throws java.io.IOException {
      return delegate.truncate(size);
    }

    @Override
    public void force(boolean metaData) throws java.io.IOException {
      if (failNextForce) {
        failNextForce = false;
        throw new java.io.IOException("simulated fsync failure");
      }
      delegate.force(metaData);
    }

    @Override
    public long transferTo(long position, long count, java.nio.channels.WritableByteChannel target)
        throws java.io.IOException {
      return delegate.transferTo(position, count, target);
    }

    @Override
    public long transferFrom(java.nio.channels.ReadableByteChannel src, long position, long count)
        throws java.io.IOException {
      return delegate.transferFrom(src, position, count);
    }

    @Override
    public int read(java.nio.ByteBuffer dst, long position) throws java.io.IOException {
      return delegate.read(dst, position);
    }

    @Override
    public int write(java.nio.ByteBuffer src, long position) throws java.io.IOException {
      return delegate.write(src, position);
    }

    @Override
    public java.nio.MappedByteBuffer map(MapMode mode, long position, long size)
        throws java.io.IOException {
      return delegate.map(mode, position, size);
    }

    @Override
    public java.nio.channels.FileLock lock(long position, long size, boolean shared)
        throws java.io.IOException {
      return delegate.lock(position, size, shared);
    }

    @Override
    public java.nio.channels.FileLock tryLock(long position, long size, boolean shared)
        throws java.io.IOException {
      return delegate.tryLock(position, size, shared);
    }

    @Override
    protected void implCloseChannel() throws java.io.IOException {
      delegate.close();
    }
  }

  /**
   * AD145: a channel-death rescan rebuilds the index into a fresh map; a lock-free reader never
   * sees a present record as unrecorded while it runs (the old clear-then-refill window), and the
   * rescan still rebuilds from disk (+) and still truncates a torn tail (-, see the torn-tail test
   * above).
   */
  @Test
  void aRescanNeverHidesARecordedFeeFromALockFreeReader(@TempDir Path dir) throws Exception {
    java.lang.reflect.Field channelField = CollateralFeeStore.class.getDeclaredField("channel");
    channelField.setAccessible(true);
    try (CollateralFeeStore s = CollateralFeeStore.open(dir)) {
      for (int i = 0; i < 1_000; i++) {
        byte[] h = new byte[32];
        h[0] = (byte) i;
        h[1] = (byte) (i >> 8);
        h[2] = 0x55;
        s.record(i, h, List.of(new CollateralFeeStore.Fee(filled(0x01), 100L + i)));
      }
      byte[] probe = new byte[32];
      probe[2] = 0x55; // block 0
      java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
      java.util.concurrent.atomic.AtomicLong misses = new java.util.concurrent.atomic.AtomicLong();
      Thread reader =
          new Thread(
              () -> {
                while (!stop.get()) {
                  if (s.fee(probe, filled(0x01)).isEmpty()) {
                    misses.incrementAndGet();
                  }
                }
              });
      reader.start();
      for (int round = 0; round < 30; round++) {
        ((java.nio.channels.FileChannel) channelField.get(s)).close(); // the channel dies
        s.record(
            100_000L + round,
            filled(0xC0 + round),
            List.of(new CollateralFeeStore.Fee(filled(0x02), 1L)));
      }
      stop.set(true);
      reader.join();
      assertEquals(0L, misses.get(), "a present record was never seen as unrecorded");
      assertEquals(OptionalLong.of(100L), s.fee(probe, filled(0x01)));
      assertEquals(1_030, s.blockCount(), "the rescan rebuilt every durable record");
    }
  }
}
