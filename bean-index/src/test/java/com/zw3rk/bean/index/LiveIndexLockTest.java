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
 * Regression: the live backends actually <em>override</em> {@code read}/{@code write} with a real
 * {@link IndexLock}. If an override were dropped, the {@link QueryIndex}/{@link LiveIndex} no-op
 * default would silently restore the old "any read can run during a write" hazard — which is a data
 * race on the plain-{@code HashMap} snapshot/LSM backends. This test fails against that default.
 */
class LiveIndexLockTest {

  @Test
  @Timeout(10)
  void inMemoryIndexWriteExcludesConcurrentRead() throws Exception {
    InMemoryIndex index = new InMemoryIndex();
    CountDownLatch writerHolding = new CountDownLatch(1);
    CountDownLatch releaseWriter = new CountDownLatch(1);
    AtomicBoolean readRan = new AtomicBoolean(false);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      pool.submit(
          () ->
              index.write(
                  () -> {
                    writerHolding.countDown();
                    awaitQuietly(releaseWriter);
                  }));
      assertTrue(writerHolding.await(5, TimeUnit.SECONDS), "writer should hold the index lock");
      Future<?> read =
          pool.submit(
              () ->
                  index.read(
                      () -> {
                        readRan.set(true);
                        return null;
                      }));
      Thread.sleep(250);
      assertFalse(readRan.get(), "a read must not run while a write holds the index lock");
      releaseWriter.countDown();
      read.get(2, TimeUnit.SECONDS);
      assertTrue(readRan.get(), "the read should proceed after the write releases");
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
