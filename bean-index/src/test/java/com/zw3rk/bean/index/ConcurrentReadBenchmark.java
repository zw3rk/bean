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

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Demonstrates the step-1 unlock (lode/plan/bean-index-100k-scaling.md): read throughput under the
 * old global {@code synchronized(index)} monitor (flat — one core) vs the new {@link IndexLock} read
 * lock (scales with cores). Prints a table; asserts the new model meaningfully outpaces the old at
 * high thread counts, and actually scales with thread count. Guarded by core count so it never fails
 * on a constrained runner.
 */
final class ConcurrentReadBenchmark {

  private static final int ADDRESSES = 4000;
  private static final int LOOKUPS_PER_OP = 8; // a meatier critical section than a single lookup
  private static final long WARMUP_MS = 200;
  private static final long MEASURE_MS = 700;

  @Test
  @Timeout(180)
  void readsScaleWithCoresUnlikeTheOldMonitor() throws Exception {
    int cores = Runtime.getRuntime().availableProcessors();
    Assumptions.assumeTrue(cores >= 4, "needs >= 4 cores to show the concurrency unlock");

    InMemoryIndex index = new InMemoryIndex();
    byte[][] addrs = new byte[ADDRESSES][];
    for (int i = 0; i < ADDRESSES; i++) {
      byte[] a = Fixtures.baseAddress(i & 0xFF, (i >> 8) & 0xFF);
      addrs[i] = a;
      index.apply(
          new IngestBlock(
              Fixtures.point((i + 1) * 10L, i + 1),
              i + 1L,
              List.of(
                  Fixtures.btx(
                      Fixtures.tx(i + 1, List.of(), List.of(Fixtures.adaOut(a, 1_000_000L)))))));
    }

    // One "op" does LOOKUPS_PER_OP address lookups, the whole batch under one lock acquisition —
    // mirroring how a request holds the lock for its read work.
    Runnable oldOp =
        () -> {
          synchronized (index) { // the model before this change: serialize all reads
            for (int k = 0; k < LOOKUPS_PER_OP; k++) {
              index.matchesByAddress(addrs[idx(addrs.length)]);
            }
          }
        };
    Runnable newOp =
        () ->
            index.read(
                () -> {
                  for (int k = 0; k < LOOKUPS_PER_OP; k++) {
                    index.matchesByAddress(addrs[idx(addrs.length)]);
                  }
                  return null;
                });

    int[] threadCounts = {1, 2, 4, Math.min(8, cores)};
    System.out.println(
        "\n[concurrent-read-benchmark] cores="
            + cores
            + ", addresses="
            + ADDRESSES
            + ", lookups/op="
            + LOOKUPS_PER_OP);
    System.out.printf("%8s | %18s | %18s | %8s%n", "threads", "old monitor op/s", "read lock op/s", "speedup");
    System.out.println("---------+--------------------+--------------------+---------");

    double newAt1 = 0;
    double newAtMax = 0;
    double oldAtMax = 0;
    int maxThreads = threadCounts[threadCounts.length - 1];
    for (int t : threadCounts) {
      double oldOps = throughput(t, oldOp);
      double newOps = throughput(t, newOp);
      System.out.printf("%8d | %18.0f | %18.0f | %7.2fx%n", t, oldOps, newOps, newOps / oldOps);
      if (t == 1) {
        newAt1 = newOps;
      }
      if (t == maxThreads) {
        newAtMax = newOps;
        oldAtMax = oldOps;
      }
    }
    System.out.println();

    assertTrue(
        newAtMax > oldAtMax * 1.5,
        "at " + maxThreads + " threads the read lock should outpace the serialized monitor");
    assertTrue(
        newAtMax > newAt1 * 1.5, "reads should scale with thread count under the read lock");
  }

  /** Run {@code op} on {@code threads} workers; return measured ops/s after a warm-up. */
  private static double throughput(int threads, Runnable op) throws InterruptedException {
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      AtomicBoolean warming = new AtomicBoolean(true);
      AtomicBoolean stop = new AtomicBoolean(false);
      LongAdder measured = new LongAdder();
      CountDownLatch ready = new CountDownLatch(threads);
      CountDownLatch go = new CountDownLatch(1);
      for (int i = 0; i < threads; i++) {
        pool.submit(
            () -> {
              ready.countDown();
              awaitQuietly(go);
              while (!stop.get()) {
                op.run();
                if (!warming.get()) {
                  measured.increment();
                }
              }
            });
      }
      ready.await();
      go.countDown();
      Thread.sleep(WARMUP_MS);
      warming.set(false);
      long start = System.nanoTime();
      Thread.sleep(MEASURE_MS);
      stop.set(true);
      double seconds = (System.nanoTime() - start) / 1e9;
      pool.shutdown();
      pool.awaitTermination(10, TimeUnit.SECONDS);
      return measured.sum() / seconds;
    } finally {
      pool.shutdownNow();
    }
  }

  private static int idx(int bound) {
    return java.util.concurrent.ThreadLocalRandom.current().nextInt(bound);
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await(10, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
