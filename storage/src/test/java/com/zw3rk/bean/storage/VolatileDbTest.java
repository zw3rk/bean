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

import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Append-only persistence and index rebuild for {@link VolatileDb}. */
final class VolatileDbTest {

  private static byte[] block(int n, int fill) {
    byte[] b = new byte[n];
    Arrays.fill(b, (byte) fill);
    return b;
  }

  @Test
  void storesAndReadsBack(@TempDir Path dir) {
    Path file = dir.resolve("volatile.dat");
    byte[] b10 = block(100, 0xAA);
    byte[] b11 = block(250, 0xBB);
    try (VolatileDb db = new VolatileDb(file)) {
      db.put(10, b10);
      db.put(11, b11);
      assertEquals(2, db.size());
      assertArrayEquals(b10, db.get(10).orElseThrow());
      assertArrayEquals(b11, db.get(11).orElseThrow());
      assertTrue(db.get(12).isEmpty());
    }
  }

  @Test
  void skipsDuplicateBlockNumbers(@TempDir Path dir) {
    Path file = dir.resolve("volatile.dat");
    byte[] b = block(128, 0x5A);
    try (VolatileDb db = new VolatileDb(file)) {
      assertTrue(db.put(7, b), "first put writes");
      assertFalse(db.put(7, b), "a duplicate blockNo is skipped — no second on-disk record (M-10)");
      assertEquals(1, db.size());
    }
    try (VolatileDb reopened = new VolatileDb(file)) {
      assertEquals(1, reopened.size());
      assertArrayEquals(b, reopened.get(7).orElseThrow());
    }
  }

  @Test
  void hc52AReorgedReplacementAtTheSameHeightIsStoredAndServed(@TempDir Path dir) {
    // HC52: the probe re-persists the tip each pass; after a reorg the new chain's block at the
    // same number must replace the abandoned fork's body, not be dropped first-write-wins.
    Path file = dir.resolve("volatile.dat");
    byte[] oldFork = block(128, 0x5A);
    byte[] newChain = block(96, 0x6B);
    try (VolatileDb db = new VolatileDb(file)) {
      assertTrue(db.put(7, oldFork));
      assertTrue(db.put(7, newChain), "a different body at the same number is written");
      assertArrayEquals(newChain, db.get(7).orElseThrow(), "and served from then on");
      assertFalse(db.put(7, newChain), "the same body again is still a no-op (M-10)");
      assertEquals(1, db.size());
    }
    try (VolatileDb reopened = new VolatileDb(file)) {
      assertArrayEquals(newChain, reopened.get(7).orElseThrow(), "the rescan keeps the latest");
      assertEquals(1, reopened.size());
    }
  }

  @Test
  void survivesReopen(@TempDir Path dir) {
    Path file = dir.resolve("volatile.dat");
    byte[] b42 = block(512, 0xCD);
    try (VolatileDb db = new VolatileDb(file)) {
      db.put(42, b42);
    }
    // Reopen: the index must be rebuilt by scanning the file.
    try (VolatileDb reopened = new VolatileDb(file)) {
      assertEquals(1, reopened.size());
      assertArrayEquals(b42, reopened.get(42).orElseThrow());
    }
  }

  @Test
  void truncatedTailRecovery(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("volatile.dat");
    byte[] b = block(200, 0xAA);
    try (VolatileDb db = new VolatileDb(file)) {
      db.put(10, b);
    }
    // Truncate the file mid-record to simulate a crash.
    long fullSize = java.nio.file.Files.size(file);
    try (var ch =
        java.nio.channels.FileChannel.open(file, java.nio.file.StandardOpenOption.WRITE)) {
      ch.truncate(fullSize - 5);
    }
    // Reopen: the truncated tail should be dropped.
    try (VolatileDb reopened = new VolatileDb(file)) {
      assertEquals(0, reopened.size(), "truncated tail dropped, store is empty");
      assertTrue(reopened.get(10).isEmpty());
    }
  }

  @Test
  void largeBlockNumbers(@TempDir Path dir) {
    Path file = dir.resolve("volatile.dat");
    byte[] b = block(128, 0x1A);
    try (VolatileDb db = new VolatileDb(file)) {
      assertTrue(db.put(Long.MAX_VALUE - 1, b));
      assertEquals(1, db.size());
      assertArrayEquals(b, db.get(Long.MAX_VALUE - 1).orElseThrow());
    }
  }

  @Test
  void zeroLengthBlock(@TempDir Path dir) {
    Path file = dir.resolve("volatile.dat");
    try (VolatileDb db = new VolatileDb(file)) {
      assertTrue(db.put(1, new byte[0]));
      assertEquals(1, db.size());
      byte[] got = db.get(1).orElseThrow();
      assertEquals(0, got.length);
    }
    // Survives reopen with zero-length block
    try (VolatileDb reopened = new VolatileDb(file)) {
      assertEquals(1, reopened.size());
      assertEquals(0, reopened.get(1).orElseThrow().length);
    }
  }

  @Test
  void getOnEmptyStoreReturnsEmpty(@TempDir Path dir) {
    try (VolatileDb db = new VolatileDb(dir.resolve("volatile.dat"))) {
      assertTrue(db.get(0).isEmpty());
      assertTrue(db.get(42).isEmpty());
    }
  }

  @Test
  void sizeOnEmptyStoreIsZero(@TempDir Path dir) {
    try (VolatileDb db = new VolatileDb(dir.resolve("volatile.dat"))) {
      assertEquals(0, db.size());
    }
  }

  @Test
  void concurrentAccess(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("volatile.dat");
    int n = 200;
    java.util.concurrent.atomic.AtomicBoolean done =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    java.util.concurrent.atomic.AtomicReference<Throwable> failure =
        new java.util.concurrent.atomic.AtomicReference<>();

    try (VolatileDb db = new VolatileDb(file)) {
      Thread writer =
          new Thread(
              () -> {
                try {
                  for (int i = 0; i < n; i++) {
                    db.put(i, block(64, i));
                  }
                } catch (Throwable e) {
                  failure.set(e);
                } finally {
                  done.set(true);
                }
              });
      writer.start();

      Thread[] readers = new Thread[2];
      for (int r = 0; r < readers.length; r++) {
        readers[r] =
            new Thread(
                () -> {
                  try {
                    while (!done.get()) {
                      db.get((long) (Math.random() * n))
                          .ifPresent(block -> assertEquals(64, block.length));
                    }
                  } catch (Throwable e) {
                    failure.compareAndSet(null, e);
                  }
                });
        readers[r].start();
      }

      writer.join();
      for (Thread reader : readers) {
        reader.join();
      }

      if (failure.get() != null) {
        throw new AssertionError("concurrent access failed", failure.get());
      }
      assertEquals(n, db.size());
    }
  }

  @Test
  void poisonedDurabilityFailsClosed(@TempDir Path dir) {
    Path file = dir.resolve("volatile.dat");
    try (VolatileDb db = new VolatileDb(file)) {
      assertTrue(db.put(1, block(10, 0xAA)));
      db.poisonDurabilityForTest();
      assertThrows(
          StorageException.class,
          () -> db.put(2, block(10, 0xBB)),
          "after an unrecoverable fsync failure no later put may report durability");
      assertArrayEquals(block(10, 0xAA), db.get(1).orElseThrow());
    }
  }

  @Test
  void failedPutHealsTheTornTailAndReportsTheHealFailure(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("volatile.dat");
    // No try-with-resources: the channel is closed out from under the db below, so close()
    // itself could not force; the dead channel is already released.
    VolatileDb db = new VolatileDb(file);
    assertTrue(db.put(1, block(10, 0xAA)));
    // Close the channel out from under the db: the next put's header write fails with a
    // ClosedChannelException, and the torn-tail heal (truncate + force on the dead channel)
    // fails too — both surface on the failure, the heal suppressed on the write cause
    // (the Segment/EbTxStore posture).
    java.lang.reflect.Field channelField = VolatileDb.class.getDeclaredField("channel");
    channelField.setAccessible(true);
    ((java.nio.channels.FileChannel) channelField.get(db)).close();
    StorageException failure =
        assertThrows(
            StorageException.class,
            () -> db.put(2, block(10, 0xBB)),
            "a write failure must not report durability");
    assertTrue(
        failure.getMessage().contains("appending block 2"),
        "the failure names the block, was: " + failure.getMessage());
    assertEquals(
        1, failure.getCause().getSuppressed().length, "the failed heal is attached, not swallowed");
    assertEquals(1, db.size(), "the failed put leaves the index untouched");
  }
}
