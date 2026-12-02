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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class StorageCloseAndCleanupRegressionTest {
  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  @Test
  void unlinkFailuresCannotStrandAnyDisplacedMapping(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seeded(dir)) {
      List<UtxoRun> displaced = store.runsForTest();
      AtomicInteger attempts = new AtomicInteger();
      try (AutoCloseable hook =
          RollbackUtxoStoreSupport.runAtForTest(
              RollbackUtxoStoreSupport.FaultPoint.AFTER_OLD_RUN_DELETE,
              () -> {
                attempts.incrementAndGet();
                for (UtxoRun run : displaced) {
                  assertTrue(run.mappingClosed(), "all mappings close before the first unlink");
                }
                throw new RollbackUtxoStoreSupport.InjectedFailure("unlink failed");
              })) {
        RuntimeException failure =
            assertThrows(RollbackUtxoStoreSupport.InjectedFailure.class, store::compactOnce);
        assertEquals(1, failure.getSuppressed().length, "retain both cleanup failures");
      }
      assertEquals(2, attempts.get(), "cleanup reaches every displaced run");
      assertEquals(1, store.runCount(), "the committed merged run remains authoritative");
      assertValues(store);
    }
    try (LsmUtxoStore reopened = LsmUtxoStore.open(dir, BPK, 2)) {
      assertEquals(1, reopened.runCount());
      assertValues(reopened);
    }
  }

  @Test
  void retirementPreservesAnExistingReaderLeaseDuringFailedCleanup(@TempDir Path dir)
      throws Exception {
    try (LsmUtxoStore store = seeded(dir)) {
      List<UtxoRun> displaced = store.runsForTest();
      for (UtxoRun run : displaced) {
        assertTrue(run.tryAcquire());
      }
      try {
        try (AutoCloseable hook =
            RollbackUtxoStoreSupport.runAtForTest(
                RollbackUtxoStoreSupport.FaultPoint.AFTER_OLD_RUN_DELETE,
                () -> {
                  throw new RollbackUtxoStoreSupport.InjectedFailure("unlink failed");
                })) {
          assertThrows(RollbackUtxoStoreSupport.InjectedFailure.class, store::compactOnce);
        }
        for (UtxoRun run : displaced) {
          assertFalse(run.mappingClosed(), "an existing reader keeps its mapping");
          boolean acquired = run.tryAcquire();
          if (acquired) {
            run.release();
          }
          assertFalse(acquired, "every displaced run rejects new readers");
        }
      } finally {
        for (UtxoRun run : displaced) {
          run.release();
        }
      }
      for (UtxoRun run : displaced) {
        assertTrue(run.mappingClosed(), "the final reader releases every retired mapping");
      }
    }
  }

  private static LsmUtxoStore seeded(Path dir) throws Exception {
    LsmUtxoStore store = LsmUtxoStore.create(dir, BPK, 2);
    for (int i = 1; i <= 2; i++) {
      store.put(txId(i), 0, new byte[] {(byte) i}, i);
      store.flush(i);
    }
    return store;
  }

  private static void assertValues(LsmUtxoStore store) {
    for (int i = 1; i <= 2; i++) {
      assertArrayEquals(new byte[] {(byte) i}, store.get(txId(i), 0).orElseThrow());
    }
  }

  private static byte[] txId(int i) {
    byte[] id = new byte[32];
    id[31] = (byte) i;
    return id;
  }

  @Test
  void segmentClosesItsChannelWhenForceFails(@TempDir Path dir) throws Exception {
    Segment segment = new Segment(0, dir.resolve("segment.dat"));
    FailingForceChannel channel = new FailingForceChannel(new IOException("force failed"));
    installChannel(segment, channel);
    assertThrows(StorageException.class, segment::close);
    assertFalse(channel.isOpen(), "force failure must not leak the descriptor");
  }

  @Test
  void immutableCloseAttemptsEverySegmentAndAggregatesFailures(@TempDir Path dir) throws Exception {
    ImmutableDb db = new ImmutableDb(dir, new SealPolicy(1, Long.MAX_VALUE, 0));
    for (int n = 0; n < 3; n++) {
      db.append(n, n, txId(n), new byte[] {1}, new byte[] {2});
    }
    Field field = ImmutableDb.class.getDeclaredField("segments");
    field.setAccessible(true);
    Map<?, ?> segments = (Map<?, ?>) field.get(db);
    List<FailingForceChannel> channels = new ArrayList<>();
    for (Object value : segments.values()) {
      FailingForceChannel channel = new FailingForceChannel(new IOException("force failed"));
      installChannel((Segment) value, channel);
      channels.add(channel);
    }
    StorageException failure = assertThrows(StorageException.class, db::close);
    assertEquals(3, channels.size());
    assertEquals(2, failure.getSuppressed().length, "retain failures from later segments");
    for (FailingForceChannel channel : channels) {
      assertTrue(channel.forceCalled.get(), "every segment is attempted");
      assertFalse(channel.isOpen(), "every descriptor is released");
    }
  }

  @Test
  void closedChainRejectsBothAppendPathsWithoutAnnouncing(@TempDir Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir), 2);
    AtomicInteger announced = new AtomicInteger();
    db.adoptionObserver((bn, sl, hash) -> announced.incrementAndGet());
    db.close();
    long version = db.tipVersion();
    ChainDb.Block block = new ChainDb.Block(0, 0, txId(0), new byte[0], new byte[] {1}, new byte[] {2});
    assertThrows(StorageException.class, () -> db.addBlock(block));
    assertThrows(StorageException.class, () -> db.addBlockTimed(block, new long[ChainDb.TIMED_LEN]));
    assertEquals(version, db.tipVersion());
    assertEquals(0, announced.get());
  }

  private static void installChannel(Segment segment, FileChannel replacement) throws Exception {
    Field field = Segment.class.getDeclaredField("channel");
    field.setAccessible(true);
    FileChannel previous = (FileChannel) field.get(segment);
    if (previous != null) {
      previous.close();
    }
    field.set(segment, replacement);
  }
  /** A channel whose {@code force} always fails, so the caller's handling is observable. */
  private static final class FailingForceChannel extends FileChannel {
    private final IOException failure;
    final java.util.concurrent.atomic.AtomicBoolean forceCalled =
        new java.util.concurrent.atomic.AtomicBoolean();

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
}
