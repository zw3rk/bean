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
package com.zw3rk.bean.network.mux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The priority-aware egress gate ({@link EgressScheduler}): a ready HIGH (consensus) writer is
 * admitted to the bearer ahead of any waiting LOW (best-effort) writer, and HIGH is never starved
 * by any volume of queued LOW writers — the property that keeps a TxSubmission2 flood from freezing
 * the follow. Tested deterministically: the scheduler exposes its parked-writer counts, so a test
 * can arrange an exact backlog before releasing the bearer and asserting the admission order — no
 * sleeps, no reliance on thread-scheduling luck.
 */
final class EgressSchedulerTest {

  /** Spin (park briefly) until {@code cond} holds, or fail after a generous bound. */
  private static void awaitUntil(String what, BooleanSupplier cond) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        fail("timed out waiting for: " + what);
      }
      LockSupport.parkNanos(100_000); // 0.1 ms, CPU-friendly
    }
  }

  /**
   * A worker that acquires the bearer at {@code priority}, records its class in {@code order} the
   * instant it is admitted, then immediately releases — so {@code order} captures the exact
   * admission sequence.
   */
  private static Thread queuedWorker(
      EgressScheduler s, EgressPriority priority, ConcurrentLinkedQueue<EgressPriority> order) {
    return new Thread(
        () -> {
          s.begin(priority);
          try {
            order.add(priority);
          } finally {
            s.end();
          }
        },
        "egress-" + priority);
  }

  @Test
  @Timeout(15)
  void highIsAdmittedBeforeAnyWaitingLow() throws InterruptedException {
    EgressScheduler s = new EgressScheduler();
    ConcurrentLinkedQueue<EgressPriority> order = new ConcurrentLinkedQueue<>();

    // A holder occupies the bearer so everything else must queue.
    CountDownLatch release = new CountDownLatch(1);
    Thread holder =
        new Thread(
            () -> {
              s.begin(EgressPriority.HIGH);
              try {
                release.await();
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              } finally {
                s.end();
              }
            },
            "egress-holder");
    holder.start();
    awaitUntil("holder to occupy the bearer", s::busyForTest);

    // Queue several LOW writers FIRST, then a single HIGH writer LAST — the adversarial order: a
    // FIFO/arbitrary scheduler would serve the LOWs before the late HIGH.
    List<Thread> lows = new ArrayList<>();
    for (int i = 0; i < 5; i++) {
      Thread t = queuedWorker(s, EgressPriority.LOW, order);
      lows.add(t);
      t.start();
    }
    awaitUntil("5 LOW writers to park", () -> s.waitingLowForTest() == 5);

    Thread high = queuedWorker(s, EgressPriority.HIGH, order);
    high.start();
    awaitUntil("the HIGH writer to park", () -> s.waitingHighForTest() == 1);

    // Release the bearer: the HIGH writer must be admitted before any of the 5 queued LOW writers,
    // despite having arrived last.
    release.countDown();

    holder.join(TimeUnit.SECONDS.toMillis(10));
    high.join(TimeUnit.SECONDS.toMillis(10));
    for (Thread t : lows) {
      t.join(TimeUnit.SECONDS.toMillis(10));
    }

    List<EgressPriority> seq = new ArrayList<>(order);
    assertEquals(6, seq.size(), "all queued writers should have been admitted");
    assertEquals(EgressPriority.HIGH, seq.get(0), "HIGH must be admitted before any waiting LOW");
    for (int i = 1; i < seq.size(); i++) {
      assertEquals(EgressPriority.LOW, seq.get(i), "the LOW backlog should follow the HIGH writer");
    }
  }

  /**
   * The anti-starvation property: no matter how large the LOW backlog, a single waiting HIGH writer
   * is admitted first — HIGH egress does not degrade with LOW volume.
   */
  @Test
  @Timeout(20)
  void highIsNotStarvedByAnyVolumeOfLow() throws InterruptedException {
    EgressScheduler s = new EgressScheduler();
    ConcurrentLinkedQueue<EgressPriority> order = new ConcurrentLinkedQueue<>();

    CountDownLatch release = new CountDownLatch(1);
    Thread holder =
        new Thread(
            () -> {
              s.begin(EgressPriority.LOW); // a best-effort message currently in flight
              try {
                release.await();
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              } finally {
                s.end();
              }
            },
            "egress-holder");
    holder.start();
    awaitUntil("holder to occupy the bearer", s::busyForTest);

    // A large LOW backlog — the "flood".
    int flood = 200;
    List<Thread> lows = new ArrayList<>();
    for (int i = 0; i < flood; i++) {
      Thread t = queuedWorker(s, EgressPriority.LOW, order);
      lows.add(t);
      t.start();
    }
    awaitUntil(flood + " LOW writers to park", () -> s.waitingLowForTest() == flood);

    Thread high = queuedWorker(s, EgressPriority.HIGH, order);
    high.start();
    awaitUntil("the HIGH writer to park", () -> s.waitingHighForTest() == 1);

    release.countDown();

    holder.join(TimeUnit.SECONDS.toMillis(15));
    high.join(TimeUnit.SECONDS.toMillis(15));
    for (Thread t : lows) {
      t.join(TimeUnit.SECONDS.toMillis(15));
    }

    List<EgressPriority> seq = new ArrayList<>(order);
    assertEquals(flood + 1, seq.size());
    // HIGH's position in the admission order is 0 regardless of the flood size: its latency is
    // bounded by the one in-flight message, not by the backlog depth.
    assertEquals(
        EgressPriority.HIGH, seq.get(0), "HIGH must jump the entire LOW backlog of " + flood);
  }

  @Test
  @Timeout(15)
  void lowProceedsWhenNoHighIsWaiting() throws InterruptedException {
    // Default-safety / no-regression: with no HIGH contention, a LOW writer runs immediately — the
    // scheduler adds no latency to the common case.
    EgressScheduler s = new EgressScheduler();
    ConcurrentLinkedQueue<EgressPriority> order = new ConcurrentLinkedQueue<>();

    Thread a = queuedWorker(s, EgressPriority.LOW, order);
    Thread b = queuedWorker(s, EgressPriority.LOW, order);
    a.start();
    b.start();
    a.join(TimeUnit.SECONDS.toMillis(10));
    b.join(TimeUnit.SECONDS.toMillis(10));

    assertEquals(2, order.size(), "both LOW writers must complete without a HIGH ever appearing");
    assertTrue(order.stream().allMatch(p -> p == EgressPriority.LOW));
  }

  @Test
  @Timeout(15)
  void shutdownWakesAParkedWriterWhichFailsFast() throws InterruptedException {
    // Teardown must not leave a parked writer hung (e.g. a LOW writer waiting behind a HIGH backlog
    // when the bearer is closed). shutdown() wakes it and it fails fast.
    EgressScheduler s = new EgressScheduler();

    CountDownLatch release = new CountDownLatch(1);
    Thread holder =
        new Thread(
            () -> {
              s.begin(EgressPriority.HIGH);
              try {
                release.await();
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              } finally {
                s.end();
              }
            },
            "egress-holder");
    holder.start();
    awaitUntil("holder to occupy the bearer", s::busyForTest);

    AtomicReference<Throwable> parkedOutcome = new AtomicReference<>();
    Thread parked =
        new Thread(
            () -> {
              try {
                s.begin(EgressPriority.LOW);
                s.end(); // should not reach here
              } catch (Throwable t) {
                parkedOutcome.set(t);
              }
            },
            "egress-parked");
    parked.start();
    awaitUntil("the LOW writer to park", () -> s.waitingLowForTest() == 1);

    s.shutdown();
    parked.join(TimeUnit.SECONDS.toMillis(10));

    assertTrue(
        parkedOutcome.get() instanceof MuxException,
        "a parked writer must fail fast on shutdown, got: " + parkedOutcome.get());

    // A fresh begin() after shutdown also fails fast rather than blocking.
    assertThrows(MuxException.class, () -> s.begin(EgressPriority.HIGH));

    release.countDown();
    holder.join(TimeUnit.SECONDS.toMillis(10));
  }
}
