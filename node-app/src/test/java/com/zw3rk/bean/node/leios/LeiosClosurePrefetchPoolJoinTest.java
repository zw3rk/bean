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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.EbFoldingBlockSink;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * WS97 — {@link LeiosClosurePrefetchPool#joinInFlight}: the certifying-fetch join peek, in
 * isolation. {@code true} while a prefetch dial for the exact EB hash is running; {@code false}
 * once it has finished (landed or missed) or when nothing was ever scheduled. See {@link
 * com.zw3rk.bean.node.Regression_ws97_certifying_fetch_joins_inflight_prefetch} for the
 * end-to-end proof that this stops the certifying fetch re-dialling.
 */
final class LeiosClosurePrefetchPoolJoinTest {

  private static byte[] eb(int seed) {
    byte[] b = new byte[32];
    b[0] = (byte) seed;
    return b;
  }

  private static void awaitUninterruptibly(CountDownLatch latch) {
    try {
      assertTrue(latch.await(5, TimeUnit.SECONDS));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private static void awaitCondition(java.util.function.BooleanSupplier condition)
      throws InterruptedException {
    long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadlineNanos) {
        throw new AssertionError("condition not met within 5s");
      }
      Thread.sleep(10);
    }
  }

  @Test
  @Timeout(10)
  void trueWhileTheDialIsRunningAndFalseOnceItCompletes() throws InterruptedException {
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    LeiosClosurePrefetchPool pool =
        new LeiosClosurePrefetchPool(
            (slot, ebHash) -> {
              started.countDown();
              awaitUninterruptibly(release);
              return true;
            },
            EbFoldingBlockSink.ClosureResolver.NONE,
            null,
            4,
            2);
    byte[] ebHash = eb(1);
    pool.schedule(100, ebHash);
    assertTrue(started.await(5, TimeUnit.SECONDS));

    assertTrue(pool.joinInFlight(ebHash), "a live prefetch for this EB must be joinable");
    assertEquals(1, pool.joined());

    release.countDown();
    awaitCondition(() -> pool.succeeded() == 1);
    assertFalse(pool.joinInFlight(ebHash), "a finished prefetch has nothing left to join");
    assertEquals(1, pool.joined(), "a finished prefetch must not be counted as a further join");
  }

  @Test
  void falseWhenNothingWasEverScheduled() {
    LeiosClosurePrefetchPool pool =
        new LeiosClosurePrefetchPool(
            (slot, ebHash) -> true, EbFoldingBlockSink.ClosureResolver.NONE, null, 4, 2);
    assertFalse(pool.joinInFlight(eb(2)));
    assertEquals(0, pool.joined());
  }

  @Test
  void falseForANullEbHash() {
    LeiosClosurePrefetchPool pool =
        new LeiosClosurePrefetchPool(
            (slot, ebHash) -> true, EbFoldingBlockSink.ClosureResolver.NONE, null, 4, 2);
    assertFalse(pool.joinInFlight(null));
    assertEquals(0, pool.joined());
  }

  @Test
  @Timeout(10)
  void falseOnceTheGlobalBoundSkippedItEntirely() throws InterruptedException {
    // A spent bound means schedule() never started a dial at all (see
    // LeiosClosurePrefetchPoolTest.globalBoundSkipsRatherThanQueuesBeyondParallelism) — the
    // certifying fetch must dial itself rather than "join" a prefetch that never ran.
    CountDownLatch holdFirst = new CountDownLatch(1);
    CountDownLatch firstStarted = new CountDownLatch(1);
    LeiosClosurePrefetchPool pool =
        new LeiosClosurePrefetchPool(
            (slot, ebHash) -> {
              firstStarted.countDown();
              awaitUninterruptibly(holdFirst);
              return true;
            },
            EbFoldingBlockSink.ClosureResolver.NONE,
            null,
            1, // global parallelism = 1
            1);
    pool.schedule(100, eb(3)); // takes the only slot
    assertTrue(firstStarted.await(5, TimeUnit.SECONDS));
    byte[] skipped = eb(4);
    pool.schedule(200, skipped); // bound spent: skipped, never started
    assertEquals(1, pool.skippedAtBound());
    assertFalse(pool.joinInFlight(skipped), "a bound-skipped EB was never in flight to join");
    holdFirst.countDown();
  }
}
