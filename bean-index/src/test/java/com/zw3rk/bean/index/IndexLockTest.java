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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Concurrency contract for {@link IndexLock} (bean-index 100k-scaling, step 1).
 *
 * <p>The negative tests ({@link #writeBlocksConcurrentRead}, {@link #writeWaitsForInFlightRead})
 * fail against a no-op lock — they pin that the write lock actually excludes readers, which is what
 * makes block apply / rollback / {@code close()} safe against concurrent reads (and preserves the
 * use-after-close fix). The positive test ({@link #concurrentReadsOverlap}) fails if reads were
 * mutually exclusive — it pins the actual throughput unlock.
 */
class IndexLockTest {

  @Test
  void readReturnsSupplierValue() {
    IndexLock lock = new IndexLock();
    assertEquals(42, lock.read(() -> 42));
  }

  /** (+) Two reads must be inside {@code read()} simultaneously — impossible if reads were serial. */
  @Test
  @Timeout(10)
  void concurrentReadsOverlap() throws Exception {
    IndexLock lock = new IndexLock();
    CountDownLatch bothInside = new CountDownLatch(2);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Runnable reader =
          () ->
              lock.read(
                  () -> {
                    bothInside.countDown();
                    awaitQuietly(release);
                    return null;
                  });
      Future<?> a = pool.submit(reader);
      Future<?> b = pool.submit(reader);
      assertTrue(
          bothInside.await(5, TimeUnit.SECONDS), "both reads should be inside read() concurrently");
      release.countDown();
      a.get(2, TimeUnit.SECONDS);
      b.get(2, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
  }

  /** (-) A read must block while a write holds the lock. */
  @Test
  @Timeout(10)
  void writeBlocksConcurrentRead() throws Exception {
    IndexLock lock = new IndexLock();
    CountDownLatch writerHolding = new CountDownLatch(1);
    CountDownLatch releaseWriter = new CountDownLatch(1);
    AtomicBoolean readRan = new AtomicBoolean(false);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      pool.submit(
          () ->
              lock.write(
                  () -> {
                    writerHolding.countDown();
                    awaitQuietly(releaseWriter);
                  }));
      assertTrue(writerHolding.await(5, TimeUnit.SECONDS), "writer should hold the lock");
      Future<?> read =
          pool.submit(
              () ->
                  lock.read(
                      () -> {
                        readRan.set(true);
                        return null;
                      }));
      Thread.sleep(250);
      assertFalse(readRan.get(), "read must be blocked while a write holds the lock");
      releaseWriter.countDown();
      read.get(2, TimeUnit.SECONDS);
      assertTrue(readRan.get(), "read should proceed once the write releases");
    } finally {
      pool.shutdownNow();
    }
  }

  /**
   * (-) A write (and therefore {@code close()}, which takes the write lock) must wait for an
   * in-flight read to finish before proceeding — the property that keeps a backend from freeing
   * state under a reader (use-after-close).
   */
  @Test
  @Timeout(10)
  void writeWaitsForInFlightRead() throws Exception {
    IndexLock lock = new IndexLock();
    CountDownLatch readerHolding = new CountDownLatch(1);
    CountDownLatch releaseReader = new CountDownLatch(1);
    AtomicBoolean writeRan = new AtomicBoolean(false);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      pool.submit(
          () ->
              lock.read(
                  () -> {
                    readerHolding.countDown();
                    awaitQuietly(releaseReader);
                    return null;
                  }));
      assertTrue(readerHolding.await(5, TimeUnit.SECONDS), "reader should hold the lock");
      Future<?> writer = pool.submit(() -> lock.write(() -> writeRan.set(true)));
      Thread.sleep(250);
      assertFalse(writeRan.get(), "write/close must wait for an in-flight read");
      releaseReader.countDown();
      writer.get(2, TimeUnit.SECONDS);
      assertTrue(writeRan.get(), "write should proceed once the read releases");
    } finally {
      pool.shutdownNow();
    }
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await(5, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
