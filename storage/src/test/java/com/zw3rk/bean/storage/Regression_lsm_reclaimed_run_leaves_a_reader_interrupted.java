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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A compaction reclaims a run by closing its shared {@code Arena}. Before the fix the close ran
 * while readers could still be inside the run: a platform-thread reader caught inside a {@code
 * MemorySegment} access got the close as an asynchronous exception (an {@code
 * IllegalStateException} the store retried) and HotSpot, delivering it, also set the reader's
 * interrupt status, with no {@code Thread.interrupt()} call. The reader's next interruptible
 * channel operation then failed with {@code ClosedByInterruptException} and the JDK closed that
 * channel. Found as an intermittent failure of HC21's {@code MultiForkUtxoSinkPinTest}; reproduced
 * here on the store alone.
 *
 * <p>A store read must never leave its caller interrupted, and must never clear a genuine
 * interrupt.
 */
final class Regression_lsm_reclaimed_run_leaves_a_reader_interrupted {

  private static final int KEYS = 4;
  private static final byte[] VALUE = new byte[1024 * 1024]; // long copies: readers are inside one
  private static final int READERS = 4;

  private static byte[] txId(int i) {
    byte[] t = new byte[32];
    t[0] = (byte) i;
    return t;
  }

  /** Keep rewriting the keys, flushing and compacting, so runs are reclaimed under the readers. */
  private static void churn(LsmUtxoStore store, long fromSlot, long toSlot) throws Exception {
    for (long slot = fromSlot; slot < toSlot; slot++) {
      for (int i = 0; i < KEYS; i++) {
        store.put(txId(i), 0, VALUE, slot);
      }
      store.flush(slot);
      store.compactFully();
    }
  }

  private static LsmUtxoStore seeded(Path dir) throws Exception {
    LsmUtxoStore store = LsmUtxoStore.create(dir, 10);
    for (int i = 0; i < KEYS; i++) {
      store.put(txId(i), 0, VALUE, 1);
    }
    store.flush(1);
    return store;
  }

  @Test
  void aReadRacingACompactionNeverLeavesTheReaderInterrupted(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seeded(dir)) {
      AtomicBoolean stop = new AtomicBoolean();
      AtomicLong reads = new AtomicLong();
      AtomicLong leftInterrupted = new AtomicLong();
      AtomicLong wrong = new AtomicLong();
      java.util.List<Thread> readers = new java.util.ArrayList<>();
      for (int t = 0; t < READERS; t++) {
        readers.add(
            Thread.ofPlatform()
                .start(
                    () -> {
                      while (!stop.get()) {
                        for (int i = 0; i < KEYS; i++) {
                          if (store.get(txId(i), 0).map(v -> v.length).orElse(-1) != VALUE.length) {
                            wrong.incrementAndGet();
                          }
                          reads.incrementAndGet();
                          if (Thread.interrupted()) {
                            leftInterrupted.incrementAndGet();
                          }
                        }
                      }
                    }));
      }
      try {
        churn(store, 2, 300);
      } finally {
        stop.set(true);
        for (Thread reader : readers) {
          reader.join();
        }
      }
      assertTrue(reads.get() > 100, "the reader ran: " + reads.get());
      assertEquals(0, wrong.get(), "reads returned a wrong value");
      assertEquals(
          0, leftInterrupted.get(), "reads left the reader interrupted (of " + reads.get() + ")");
    }
  }

  /**
   * Positive control: a genuine {@link Thread#interrupt()} of a reader racing compaction stays set
   * through every later read (no read clears it) and every read still answers.
   */
  @Test
  void aGenuineInterruptOfAReaderIsKeptThroughItsReads(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seeded(dir)) {
      AtomicBoolean stop = new AtomicBoolean();
      AtomicLong readsAfterInterrupt = new AtomicLong();
      AtomicLong lost = new AtomicLong();
      AtomicLong wrong = new AtomicLong();
      AtomicBoolean interruptSent = new AtomicBoolean();
      Thread reader =
          Thread.ofPlatform()
              .start(
                  () -> {
                    while (!stop.get()) {
                      boolean sentBefore = interruptSent.get();
                      for (int i = 0; i < KEYS; i++) {
                        if (store.get(txId(i), 0).map(v -> v.length).orElse(-1) != VALUE.length) {
                          wrong.incrementAndGet();
                        }
                        if (sentBefore) {
                          readsAfterInterrupt.incrementAndGet();
                          if (!Thread.currentThread().isInterrupted()) {
                            lost.incrementAndGet();
                          }
                        }
                      }
                    }
                  });
      try {
        churn(store, 2, 100);
        reader.interrupt();
        interruptSent.set(true);
        churn(store, 100, 200);
      } finally {
        stop.set(true);
        reader.join();
      }
      assertTrue(
          readsAfterInterrupt.get() > 100, "reads after the interrupt: " + readsAfterInterrupt);
      assertEquals(0, wrong.get(), "reads returned a wrong value");
      assertEquals(0, lost.get(), "a read cleared the genuine interrupt");
    }
  }
}
