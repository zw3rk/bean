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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;

/**
 * The single-slot baton handoff behind {@link DeepStack#run}: uncontended callers execute on the
 * dedicated baton worker with exact value/exception handoff, nested calls run inline, contended
 * callers fall back to the pool without races, and an interrupted caller fails closed while the
 * baton stays healthy.
 */
class DeepStackBatonTest {

  private static final String BATON_THREAD_NAME = "bean-uplc-deep-stack-baton";

  @Test
  void uncontendedCallsRunOnADeepStackThreadWithExactHandoff() {
    Object sentinel = new Object();
    AtomicReference<Thread> worker = new AtomicReference<>();
    Object result =
        DeepStack.run(
            "baton",
            () -> {
              worker.set(Thread.currentThread());
              return sentinel;
            });
    assertSame(sentinel, result, "the baton must hand back the exact reference");
    assertTrue(
        worker.get().getName().startsWith("bean-uplc-deep-stack-"),
        "uncontended run must execute on a DeepStack thread, got " + worker.get().getName());

    RuntimeException boom = new RuntimeException("boom");
    RuntimeException thrown =
        assertThrowsUnchecked(
            RuntimeException.class,
            () -> {
              throw boom;
            });
    assertSame(boom, thrown, "the baton must rethrow the same RuntimeException instance");

    AssertionError err = new AssertionError("err");
    AssertionError thrownErr =
        assertThrowsUnchecked(
            AssertionError.class,
            () -> {
              throw err;
            });
    assertSame(err, thrownErr, "the baton must rethrow the same Error instance");
  }

  private static <E extends Throwable> E assertThrowsUnchecked(Class<E> type, Runnable runnable) {
    try {
      DeepStack.run(
          "baton-throws",
          () -> {
            runnable.run();
            return null;
          });
    } catch (Throwable e) {
      assertInstanceOf(type, e);
      @SuppressWarnings("unchecked")
      E out = (E) e;
      return out;
    }
    throw new AssertionError("baton run must throw");
  }

  @Test
  void nestedRunsExecuteInlineOnTheIdenticalThread() {
    AtomicReference<Thread> outer = new AtomicReference<>();
    AtomicReference<Thread> inner = new AtomicReference<>();
    String result =
        DeepStack.run(
            "outer",
            () -> {
              outer.set(Thread.currentThread());
              return DeepStack.run(
                  "inner",
                  () -> {
                    inner.set(Thread.currentThread());
                    return "done";
                  });
            });
    assertEquals("done", result);
    assertSame(outer.get(), inner.get(), "nested run must not hop threads");
  }

  @Test
  void concurrentCallsAcrossEightThreadsSucceedWithExactResults() throws Exception {
    int threads = 8;
    int iterations = 200;
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch done = new CountDownLatch(threads);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    AtomicInteger mismatches = new AtomicInteger();
    for (int t = 0; t < threads; t++) {
      Thread thread =
          new Thread(
              () -> {
                ready.countDown();
                try {
                  assertTrue(ready.await(30, TimeUnit.SECONDS));
                  for (int i = 0; i < iterations; i++) {
                    int expected = i;
                    int actual = DeepStack.run("contended", () -> expected);
                    if (actual != expected) {
                      mismatches.incrementAndGet();
                    }
                  }
                } catch (Throwable th) {
                  failure.compareAndSet(null, th);
                } finally {
                  done.countDown();
                }
              });
      thread.setDaemon(true);
      thread.start();
    }
    assertTrue(done.await(120, TimeUnit.SECONDS), "all contended tasks must complete");
    if (failure.get() != null) {
      throw new AssertionError("a contended task failed", failure.get());
    }
    assertEquals(0, mismatches.get(), "every contended call must return its exact value");
    assertEquals(
        iterations - 1,
        (int) DeepStack.run("after-contention", () -> iterations - 1),
        "the baton must serve sequential calls after contention");
  }

  @Test
  void interruptionRestoresFlagThrowsAndLeavesBatonHealthy() throws Exception {
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicReference<Thread> worker = new AtomicReference<>();
    AtomicReference<Throwable> thrown = new AtomicReference<>();
    Thread caller =
        new Thread(
            () -> {
              try {
                DeepStack.run(
                    "interrupt-probe",
                    () -> {
                      worker.set(Thread.currentThread());
                      entered.countDown();
                      try {
                        assertTrue(release.await(30, TimeUnit.SECONDS));
                      } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                      }
                      return "done";
                    });
              } catch (Throwable t) {
                thrown.set(t);
              }
            });
    caller.start();
    assertTrue(entered.await(30, TimeUnit.SECONDS));
    assertEquals(
        BATON_THREAD_NAME,
        worker.get().getName(),
        "the uncontended caller must hold the baton worker");
    caller.interrupt();
    caller.join(30_000);
    assertFalse(caller.isAlive());
    Throwable t = thrown.get();
    assertInstanceOf(IllegalStateException.class, t);
    assertTrue(t.getMessage().contains("interrupted"), "got: " + t.getMessage());
    assertInstanceOf(InterruptedException.class, t.getCause());
    assertTrue(caller.isInterrupted(), "the caller interrupt flag is restored");
    // Let the bailed task finish so the worker cleans up, then prove the baton itself — not just
    // the pool fallback — serves again.
    release.countDown();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (true) {
      String name = DeepStack.run("baton-health", () -> Thread.currentThread().getName());
      if (BATON_THREAD_NAME.equals(name)) {
        break;
      }
      if (System.nanoTime() > deadline) {
        throw new AssertionError("the baton worker did not recover after interruption");
      }
      LockSupport.parkNanos(5_000_000L);
    }
  }
}
