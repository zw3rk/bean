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
package com.zw3rk.bean.plutus.uplc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class DeepStackCancellationRaceTest {
  private static final String BATON_THREAD_NAME = "bean-uplc-deep-stack-baton";

  @Test
  @Timeout(60)
  void cancellationAndImmediateReuseNeverStrandOrInterruptTheNextCaller() throws Exception {
    for (int iteration = 0; iteration < 100; iteration++) {
      CountDownLatch entered = new CountDownLatch(1);
      CountDownLatch reuse = new CountDownLatch(1);
      AtomicBoolean release = new AtomicBoolean();
      AtomicBoolean cancellationObserved = new AtomicBoolean();
      AtomicReference<Throwable> failure = new AtomicReference<>();
      Thread cancelled =
          new Thread(
              () -> {
                try {
                  assertEquals(
                      "finished",
                      DeepStack.run(
                          "cancelled",
                          () -> {
                            entered.countDown();
                            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                            while (!release.get()) {
                              if (Thread.interrupted()) {
                                break;
                              }
                              if (System.nanoTime() >= deadline) {
                                throw new AssertionError("cancelled task was not released");
                              }
                              LockSupport.parkNanos(100_000);
                            }
                            return "finished";
                          }));
                } catch (IllegalStateException e) {
                  cancellationObserved.set(true);
                  // Completion may win the race. If cancellation wins, it must fail closed and
                  // restore the caller flag, while never delivering its interrupt to the next task.
                  if (!(e.getCause() instanceof InterruptedException)
                      || !Thread.currentThread().isInterrupted()) {
                    failure.compareAndSet(null, e);
                  }
                } catch (Throwable t) {
                  failure.compareAndSet(null, t);
                }
              },
              "deep-stack-cancelled-caller");
      Thread next =
          new Thread(
              () -> {
                try {
                  assertTrue(reuse.await(5, TimeUnit.SECONDS));
                  Thread caller = Thread.currentThread();
                  long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                  boolean usedBaton = false;
                  while (!usedBaton && System.nanoTime() < deadline) {
                    usedBaton =
                        DeepStack.run(
                            "immediate-reuse",
                            () -> {
                              // Force completion after the caller parks: spin-only probes cannot
                              // detect a lost wakeup. Also detect a stale cancellation interrupt.
                              while (caller.getState() != Thread.State.WAITING) {
                                assertFalse(Thread.interrupted(), "previous cancellation leaked");
                                if (System.nanoTime() >= deadline) {
                                  throw new AssertionError("next caller never parked");
                                }
                                LockSupport.parkNanos(100_000);
                              }
                              assertFalse(Thread.interrupted(), "previous cancellation leaked");
                              return BATON_THREAD_NAME.equals(Thread.currentThread().getName());
                            });
                  }
                  assertTrue(usedBaton, "must verify baton reuse, not only the pool fallback");
                } catch (Throwable t) {
                  failure.compareAndSet(null, t);
                }
              },
              "deep-stack-next-caller");
      cancelled.setDaemon(true);
      next.setDaemon(true);
      try {
        cancelled.start();
        next.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        cancelled.interrupt();
        reuse.countDown();
        // Alternate a task that exits only on cancellation with one completing concurrently.
        // The former guarantees the cancellation branch is exercised, the latter races cleanup.
        if ((iteration & 1) != 0) {
          release.set(true);
        }
        cancelled.join(5_000);
        next.join(5_000);
        assertFalse(cancelled.isAlive(), "cancelled caller must finish");
        assertFalse(next.isAlive(), "next caller must receive its completion wakeup");
        if ((iteration & 1) == 0) {
          assertTrue(cancellationObserved.get(), "must exercise the cancellation branch");
        }
        if (failure.get() != null) {
          throw new AssertionError("cancellation/reuse failed at iteration " + iteration, failure.get());
        }
      } finally {
        release.set(true);
        reuse.countDown();
        cancelled.interrupt();
        next.interrupt();
        cancelled.join(5_000);
        next.join(5_000);
      }
    }
  }
}
