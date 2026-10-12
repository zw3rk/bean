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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.EbFoldingBlockSink;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * WS85 — {@link LeiosClosurePrefetchPool} in isolation, independent of {@link EbFoldingBlockSink}'s
 * fold machinery: dedup (three fold sinks register the same announcement), the already-held skip,
 * the global and per-peer bounds, and that one task's failure never affects another's — the
 * properties the brief asks for ("configurable bound, default small; per-peer limits; ordering of
 * application unchanged; failure of one fetch never blocks the others; count + log"). "Ordering of
 * application" is not this class's concern: it never decides what folds (see
 * EbFoldingBlockSinkClosurePrefetchTest and the class doc).
 */
final class LeiosClosurePrefetchPoolTest {

  private static byte[] eb(int seed) {
    byte[] b = new byte[32];
    b[0] = (byte) seed;
    return b;
  }

  @Test
  @Timeout(10)
  void dedupSchedulesOnlyOnceForTheSameAnnouncement() throws InterruptedException {
    AtomicInteger dials = new AtomicInteger();
    CountDownLatch dialed = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    LeiosClosurePrefetchPool pool =
        new LeiosClosurePrefetchPool(
            (slot, ebHash) -> {
              dials.incrementAndGet();
              dialed.countDown();
              // The pool frees a hash when its dial returns, so the dedup holds only while a dial
              // is
              // in flight: keep it in flight until all three announcements have been made.
              awaitUninterruptibly(release);
              return true;
            },
            EbFoldingBlockSink.ClosureResolver.NONE,
            null,
            4,
            2);
    byte[] ebHash = eb(1);
    pool.schedule(100, ebHash);
    // The UTxO, sigma and governance fold sinks all register the SAME announcement — the second
    // (and third) schedule() for the same EB hash must not start a second dial.
    pool.schedule(100, ebHash);
    pool.schedule(100, ebHash);
    assertTrue(dialed.await(5, TimeUnit.SECONDS));
    Thread.sleep(100); // give a wrongly-scheduled extra dial a chance to land
    assertEquals(1, dials.get(), "one EB hash, one dial, however many times it is announced");
    assertEquals(1, pool.scheduled());
    release.countDown();
    awaitCondition(() -> pool.succeeded() == 1);
  }

  @Test
  void alreadyHeldSkipsTheDialEntirely() {
    AtomicInteger dials = new AtomicInteger();
    LeiosClosurePrefetchPool pool =
        new LeiosClosurePrefetchPool(
            (slot, ebHash) -> {
              dials.incrementAndGet();
              return true;
            },
            (slot, ebHash) -> Optional.of(List.of(new byte[] {1})),
            null,
            4,
            2);
    pool.schedule(100, eb(2));
    assertEquals(0, dials.get(), "already-held EBs must never be dialled");
    assertEquals(1, pool.alreadyHeld());
    assertEquals(0, pool.started());
  }

  @Test
  @Timeout(10)
  void globalBoundSkipsRatherThanQueuesBeyondParallelism() throws InterruptedException {
    CountDownLatch hold = new CountDownLatch(1);
    CountDownLatch started = new CountDownLatch(1);
    LeiosClosurePrefetchPool pool =
        new LeiosClosurePrefetchPool(
            (slot, ebHash) -> {
              started.countDown();
              awaitUninterruptibly(hold);
              return true;
            },
            EbFoldingBlockSink.ClosureResolver.NONE,
            null,
            1, // global parallelism = 1
            1);
    pool.schedule(100, eb(3)); // takes the only slot, blocks on `hold`
    assertTrue(started.await(5, TimeUnit.SECONDS));
    pool.schedule(200, eb(4)); // bound already spent: must be skipped, never queued
    assertEquals(1, pool.skippedAtBound(), "a spent global bound must skip, not block the caller");
    assertEquals(0, pool.failed());
    hold.countDown(); // release the held task so its virtual thread does not outlive the test
  }

  @Test
  @Timeout(10)
  void perPeerBoundSerializesConcurrencyToTheSamePeer() throws InterruptedException {
    AtomicInteger active = new AtomicInteger();
    AtomicInteger maxActive = new AtomicInteger();
    CountDownLatch done = new CountDownLatch(2);
    LeiosClosurePrefetchPool pool =
        new LeiosClosurePrefetchPool(
            (slot, ebHash) -> {
              int concurrentNow = active.incrementAndGet();
              maxActive.updateAndGet(prev -> Math.max(prev, concurrentNow));
              try {
                Thread.sleep(150);
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
              }
              active.decrementAndGet();
              done.countDown();
              return true;
            },
            EbFoldingBlockSink.ClosureResolver.NONE,
            "peer-host:1",
            2, // the global bound allows both at once...
            1); // ...but the per-peer bound must serialize them
    pool.schedule(100, eb(5));
    pool.schedule(200, eb(6));
    assertTrue(done.await(5, TimeUnit.SECONDS));
    assertEquals(1, maxActive.get(), "the per-peer bound must keep only one dial in flight");
    // done.countDown() (inside the dial) and pool's own succeeded-counter update (just after the
    // dial returns, in runPrefetch) are two separate statements — await the counter settling
    // rather than racing it.
    awaitCondition(() -> pool.succeeded() == 2);
  }

  @Test
  @Timeout(10)
  void aThrowingDialIsAMissAndNeverAffectsAnotherEb() throws InterruptedException {
    CountDownLatch done = new CountDownLatch(2);
    LeiosClosurePrefetchPool pool =
        new LeiosClosurePrefetchPool(
            (slot, ebHash) -> {
              try {
                if (slot == 100) {
                  throw new IllegalStateException("prefetch dial bug");
                }
                return true;
              } finally {
                done.countDown();
              }
            },
            EbFoldingBlockSink.ClosureResolver.NONE,
            null,
            4,
            2);
    pool.schedule(100, eb(7)); // throws
    pool.schedule(200, eb(8)); // must succeed regardless
    assertTrue(done.await(5, TimeUnit.SECONDS));
    // As above: await the counters rather than racing the dial's return against runPrefetch's
    // own post-dial bookkeeping.
    awaitCondition(() -> pool.failed() + pool.succeeded() == 2);
    assertEquals(1, pool.failed());
    assertEquals(1, pool.succeeded());
  }

  @Test
  void scheduleNeverThrowsEvenWhenTheResolverThrows() {
    LeiosClosurePrefetchPool pool =
        new LeiosClosurePrefetchPool(
            (slot, ebHash) -> true,
            (slot, ebHash) -> {
              throw new IllegalStateException("resolver bug");
            },
            null,
            4,
            2);
    assertDoesNotThrow(() -> pool.schedule(100, eb(9)));
  }

  @Test
  void closeStopsSchedulingNewPrefetches() {
    AtomicInteger dials = new AtomicInteger();
    LeiosClosurePrefetchPool pool =
        new LeiosClosurePrefetchPool(
            (slot, ebHash) -> {
              dials.incrementAndGet();
              return true;
            },
            EbFoldingBlockSink.ClosureResolver.NONE,
            null,
            4,
            2);
    pool.close();
    pool.schedule(100, eb(10));
    assertEquals(0, dials.get());
    assertEquals(0, pool.scheduled());
  }

  private static void awaitUninterruptibly(CountDownLatch latch) {
    try {
      assertTrue(latch.await(5, TimeUnit.SECONDS));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * Polls a condition for up to 5 s — for bookkeeping that lands a few instructions after a latch a
   * test's own dial counted down (so awaiting the latch alone races it).
   */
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
}
