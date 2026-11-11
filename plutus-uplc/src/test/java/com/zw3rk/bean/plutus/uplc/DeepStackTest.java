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
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;

class DeepStackTest {

  private static int workers() {
    return Math.max(4, Runtime.getRuntime().availableProcessors());
  }

  @Test
  void nestedRunExecutesInlineOnTheSameThread() {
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
    assertTrue(
        outer.get().getName().startsWith("bean-uplc-deep-stack-"),
        "pool workers carry the DeepStack thread name, got " + outer.get().getName());
  }

  @Test
  void twiceAsManyConcurrentTasksAsWorkersCompleteWithoutDeadlock() throws Exception {
    int n = workers() * 2;
    CountDownLatch ready = new CountDownLatch(n);
    CountDownLatch done = new CountDownLatch(n);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    for (int i = 0; i < n; i++) {
      Thread t =
          new Thread(
              () -> {
                ready.countDown();
                try {
                  assertTrue(ready.await(30, TimeUnit.SECONDS));
                  String r = DeepStack.run("outer", () -> DeepStack.run("inner", () -> "ok"));
                  if (!"ok".equals(r)) {
                    throw new AssertionError("wrong nested result " + r);
                  }
                } catch (Throwable th) {
                  failure.compareAndSet(null, th);
                } finally {
                  done.countDown();
                }
              });
      t.setDaemon(true);
      t.start();
    }
    assertTrue(done.await(120, TimeUnit.SECONDS), "all nested tasks must complete (no deadlock)");
    if (failure.get() != null) {
      throw new AssertionError("a nested task failed", failure.get());
    }
  }

  @Test
  void runtimeExceptionPropagatesIdenticallyOnBothPaths() {
    RuntimeException boom = new RuntimeException("boom");
    RuntimeException pooled = assertThrowsPooled(boom);
    assertSame(boom, pooled, "pooled path must rethrow the same instance");
    RuntimeException nested =
        DeepStack.run(
            "outer",
            () -> {
              try {
                DeepStack.run(
                    "inner",
                    () -> {
                      throw boom;
                    });
              } catch (RuntimeException e) {
                return e;
              }
              throw new AssertionError("inner must throw");
            });
    assertSame(boom, nested, "in-place path must propagate the same instance");
  }

  private static RuntimeException assertThrowsPooled(RuntimeException boom) {
    try {
      DeepStack.run(
          "pooled",
          () -> {
            throw boom;
          });
    } catch (RuntimeException e) {
      return e;
    }
    throw new AssertionError("pooled run must throw");
  }

  private static AssertionError assertThrowsPooledError(AssertionError err) {
    try {
      DeepStack.run(
          "pooled",
          () -> {
            throw err;
          });
    } catch (AssertionError e) {
      return e;
    }
    throw new AssertionError("pooled run must throw");
  }

  @Test
  void errorPropagatesIdenticallyOnBothPaths() {
    AssertionError err = new AssertionError("err");
    AssertionError pooled = assertThrowsPooledError(err);
    assertSame(err, pooled, "pooled path must rethrow the same error");
    AssertionError nested =
        DeepStack.run(
            "outer",
            () -> {
              try {
                DeepStack.run(
                    "inner",
                    () -> {
                      throw err;
                    });
              } catch (AssertionError e) {
                return e;
              }
              throw new AssertionError("inner must throw");
            });
    assertSame(err, nested, "in-place path must propagate the same error");
  }

  @Test
  void interruptionStillFailsClosedWithFlagRestored() throws Exception {
    CountDownLatch entered = new CountDownLatch(1);
    AtomicReference<Throwable> thrown = new AtomicReference<>();
    Thread caller =
        new Thread(
            () -> {
              try {
                DeepStack.run(
                    "interrupt-probe",
                    () -> {
                      entered.countDown();
                      while (!Thread.currentThread().isInterrupted()) {
                        LockSupport.park();
                      }
                      Thread.interrupted(); // clear the pool worker's flag before returning it
                      return null;
                    });
              } catch (Throwable t) {
                thrown.set(t);
              }
            });
    caller.start();
    assertTrue(entered.await(30, TimeUnit.SECONDS));
    caller.interrupt();
    caller.join(30_000);
    assertFalse(caller.isAlive());
    Throwable t = thrown.get();
    assertInstanceOf(IllegalStateException.class, t);
    assertTrue(t.getMessage().contains("interrupt-probe interrupted"), "got: " + t.getMessage());
    assertInstanceOf(InterruptedException.class, t.getCause());
    assertTrue(caller.isInterrupted(), "the caller interrupt flag is restored");
  }
}
