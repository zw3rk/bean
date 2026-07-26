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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * #139: the {@link TipEvents} bus — the event-driven seam between the follow (publisher) and the
 * producer late-spin (waiter). Unit invariants plus a randomized concurrency stress test for the
 * properties that matter on a forge path: no lost wakeup, timeouts honoured, generation monotonic,
 * broadcast to all waiters, no deadlock (node-app has no jqwik propertyTest set, so the property
 * coverage is a randomized stress loop here).
 */
final class TipEventsTest {

  private static TipEvent tip(long slot, long blockNo) {
    return new TipEvent(slot, blockNo, new byte[] {1, 2, 3}, 0L);
  }

  @Test
  void tipEventDefensivelyCopiesTheHash() {
    byte[] h = {7, 8, 9};
    TipEvent e = new TipEvent(10, 5, h, 100);
    h[0] = 99; // mutate the caller's array after construction
    assertEquals(7, e.hash()[0], "the event keeps its own copy of the hash");
  }

  @Test
  void publishUpdatesLatestAndAdvancesGeneration() {
    TipEvents bus = new TipEvents();
    assertNull(bus.latest(), "no tip before any publish");
    long g0 = bus.generation();
    TipEvent a = tip(100, 1);
    bus.publish(a);
    assertSame(a, bus.latest());
    assertTrue(bus.generation() > g0, "generation advanced");
  }

  @Test
  @Timeout(10)
  void awaitNextReturnsImmediatelyOnAlreadyAdvancedGeneration_noLostWakeup() {
    TipEvents bus = new TipEvents();
    long g0 = bus.generation(); // captured BEFORE the publish (the race the spinner guards against)
    TipEvent a = tip(100, 1);
    bus.publish(a); // publish happens between capture and await
    long t0 = System.nanoTime();
    TipEvent r = bus.awaitNext(g0, 5_000).event(); // must return at once — generation already > g0
    long ms = (System.nanoTime() - t0) / 1_000_000;
    assertSame(a, r, "returns the freshly published tip");
    assertTrue(ms < 1_000, "no lost wakeup — returned immediately, was " + ms + "ms");
  }

  @Test
  @Timeout(10)
  void awaitNextTimesOutWhenNothingNewer() {
    TipEvents bus = new TipEvents();
    bus.publish(tip(100, 1));
    long g = bus.generation();
    long t0 = System.nanoTime();
    TipEvent r = bus.awaitNext(g, 150).event(); // nothing newer than g ⇒ wait the full window
    long ms = (System.nanoTime() - t0) / 1_000_000;
    assertEquals(100, r.slot(), "returns the (unchanged) latest");
    assertTrue(ms >= 120 && ms < 3_000, "waited ~the timeout, was " + ms + "ms");
  }

  @Test
  @Timeout(10)
  void snapshotAndAwaitReturnOneAtomicGenerationEventPair() {
    TipEvents bus = new TipEvents();
    TipEvent first = tip(100, 1);
    bus.publish(first);

    TipEvents.Snapshot observed = bus.snapshot();
    assertEquals(1L, observed.generation());
    assertSame(first, observed.event());

    // A newer publish after the first atomic result must not be skipped by a separate generation
    // read. Awaiting from that exact observed generation returns the newer event/generation pair.
    TipEvent second = tip(101, 2);
    bus.publish(second);
    TipEvents.Snapshot newer = bus.awaitNext(observed.generation(), 5_000);
    assertEquals(2L, newer.generation());
    assertSame(second, newer.event());
  }

  @Test
  @Timeout(15)
  void onePublishBroadcastsToAllWaiters() throws Exception {
    TipEvents bus = new TipEvents();
    long g0 = bus.generation();
    int n = 16;
    CountDownLatch ready = new CountDownLatch(n);
    ConcurrentLinkedQueue<TipEvent> got = new ConcurrentLinkedQueue<>();
    try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
      for (int i = 0; i < n; i++) {
        exec.submit(
            () -> {
              ready.countDown();
              got.add(bus.awaitNext(g0, 10_000).event());
            });
      }
      ready.await(5, TimeUnit.SECONDS);
      Thread.sleep(50); // let all waiters park
      TipEvent a = tip(200, 2);
      bus.publish(a); // one publish
      // wait for all to report
      long deadline = System.currentTimeMillis() + 5_000;
      while (got.size() < n && System.currentTimeMillis() < deadline) {
        Thread.sleep(10);
      }
      assertEquals(n, got.size(), "every waiter woke");
      assertTrue(got.stream().allMatch(e -> e == a), "all got the published tip");
    }
  }

  @Test
  void reorgToLowerSlotStillAdvancesGeneration() {
    TipEvents bus = new TipEvents();
    bus.publish(tip(300, 10)); // slot 300, block 10
    long g = bus.generation();
    bus.publish(tip(250, 11)); // a reorg: lower slot, higher block — must still count as "newer"
    assertTrue(bus.generation() > g, "a reorg-adopted tip advances the generation");
    assertEquals(250, bus.latest().slot());
  }

  /**
   * Property/stress: under many randomized publish/await interleavings on virtual threads — every
   * waiter that captured its generation before a publish observes a wakeup; generation equals the
   * number of publishes; nothing deadlocks (the whole run completes well within the timeout).
   */
  @Test
  @Timeout(30)
  void randomizedConcurrencyInvariants() throws Exception {
    TipEvents bus = new TipEvents();
    int rounds = 300;
    AtomicInteger wokenByPublish = new AtomicInteger();
    try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
      for (int r = 0; r < rounds; r++) {
        long g = bus.generation(); // capture BEFORE the publish
        CountDownLatch parked = new CountDownLatch(1);
        Future<TipEvent> waiter =
            exec.submit(
                () -> {
                  parked.countDown();
                  return bus.awaitNext(g, 5_000).event();
                });
        parked.await(2, TimeUnit.SECONDS);
        TipEvent published = tip(1_000 + r, r);
        bus.publish(published); // exactly one publish per round
        TipEvent seen = waiter.get(5, TimeUnit.SECONDS);
        // The waiter captured g, then a publish advanced the generation ⇒ it must have observed a
        // tip at least as new as the one we published (never null, never stuck).
        assertTrue(seen != null && seen.blockNo() >= r, "round " + r + " waiter saw a fresh tip");
        if (seen == published) {
          wokenByPublish.incrementAndGet();
        }
      }
    }
    assertEquals(
        rounds, bus.generation(), "generation == number of publishes (monotonic, no loss)");
    assertTrue(wokenByPublish.get() > 0, "at least some waiters were woken by the racing publish");
  }
}
