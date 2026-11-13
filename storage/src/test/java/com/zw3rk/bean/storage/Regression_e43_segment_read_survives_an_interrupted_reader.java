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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * E43: a {@link Segment}'s read channel is shared by every reader, and a {@code FileChannel} is an
 * interruptible channel: a thread that reads through it with its interrupt flag set (the shutdown
 * interrupt, or a cancelled fetch task) gets {@code ClosedByInterruptException} and the JDK closes
 * the channel for everyone. The next reader then found a dead cached channel and failed for good.
 *
 * <p>(+) an interrupted reader does not break the next read, and the interrupt is not lost.
 */
final class Regression_e43_segment_read_survives_an_interrupted_reader {

  private static Segment.Located append(Segment seg, int n) {
    byte[] hash = new byte[32];
    hash[0] = (byte) n;
    return seg.append(n, 100L + n, hash, new byte[] {1, 2, (byte) n}, new byte[] {9, (byte) n});
  }

  @Test
  void anInterruptedReaderDoesNotPoisonTheSharedChannel(@TempDir Path dir) throws Exception {
    try (Segment seg = new Segment(0, dir.resolve("seg-00000000.dat"))) {
      Segment.Located a = append(seg, 1);
      Segment.Located b = append(seg, 2);

      AtomicReference<Throwable> failure = new AtomicReference<>();
      AtomicReference<Boolean> stillInterrupted = new AtomicReference<>();
      Thread interrupted =
          new Thread(
              () -> {
                Thread.currentThread().interrupt(); // the shutdown interrupt arrives first
                try {
                  Segment.HeaderBody hb =
                      seg.read(a.headerOffset(), a.headerLen(), a.bodyOffset(), a.bodyLen());
                  assertArrayEquals(new byte[] {1, 2, 1}, hb.header());
                } catch (Throwable t) {
                  failure.set(t);
                }
                stillInterrupted.set(Thread.currentThread().isInterrupted());
              });
      interrupted.start();
      interrupted.join();

      assertEquals(null, failure.get(), "the interrupted reader's own read completes");
      assertTrue(stillInterrupted.get(), "and its interrupt status is restored, not swallowed");

      // The next reader, on another thread, finds a working channel.
      Segment.HeaderBody next = seg.read(b.headerOffset(), b.headerLen(), b.bodyOffset(), b.bodyLen());
      assertArrayEquals(new byte[] {1, 2, 2}, next.header());
      assertArrayEquals(new byte[] {9, 2}, next.body());
    }
  }

  @Test
  void aChannelClosedByAnInterruptIsReopenedByTheNextReader(@TempDir Path dir) throws Exception {
    try (Segment seg = new Segment(0, dir.resolve("seg-00000000.dat"))) {
      Segment.Located a = append(seg, 3);
      seg.read(a.headerOffset(), a.headerLen(), a.bodyOffset(), a.bodyLen());
      // What a mid-read interrupt on another thread does to the shared channel.
      seg.closeChannelForTest();
      Segment.HeaderBody hb = seg.read(a.headerOffset(), a.headerLen(), a.bodyOffset(), a.bodyLen());
      assertArrayEquals(new byte[] {1, 2, 3}, hb.header());
    }
  }

  // ---- SecureDirectory.forceDirectory: the same shared-channel exposure ----

  @Test
  void forceDirectoryWithAPendingInterruptCompletesAndKeepsTheInterrupt(@TempDir Path dir)
      throws Exception {
    try (RollbackUtxoStoreSupport.SecureDirectory sd =
        RollbackUtxoStoreSupport.SecureDirectory.open(dir)) {
      AtomicReference<Throwable> failure = new AtomicReference<>();
      AtomicReference<Boolean> stillInterrupted = new AtomicReference<>();
      Thread t =
          new Thread(
              () -> {
                Thread.currentThread().interrupt(); // the shutdown interrupt arrives first
                try {
                  sd.forceDirectory();
                } catch (Throwable x) {
                  failure.set(x);
                }
                stillInterrupted.set(Thread.currentThread().isInterrupted());
              });
      t.start();
      t.join();
      assertEquals(null, failure.get(), "the fsync completes: an interrupt is not corruption");
      assertTrue(stillInterrupted.get(), "and the interrupt status is restored");
      sd.forceDirectory(); // the next caller's fsync works on the same handle
    }
  }

  @Test
  void forceDirectoryReopensAHandleAnInterruptedThreadClosed(@TempDir Path dir) throws Exception {
    try (RollbackUtxoStoreSupport.SecureDirectory sd =
        RollbackUtxoStoreSupport.SecureDirectory.open(dir)) {
      sd.forceDirectory();
      sd.closeDirectoryChannelForTest();
      sd.forceDirectory(); // reopened; without the fix: CorruptStoreException for ever after
    }
  }
}
