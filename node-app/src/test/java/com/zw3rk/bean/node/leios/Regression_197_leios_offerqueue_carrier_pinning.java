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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.leios.FreshestFirstFetchPolicy.Offer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * #197 same-class sweep — {@code LeiosFollow.OfferQueue.takeFreshest} must never block a virtual
 * thread in {@code Object.wait}.
 *
 * <p>The fetch worker runs on the {@code leios-fetch} <em>virtual</em> thread ({@code
 * LeiosFollow.start}) and, on an idle queue, sat in a 200 ms {@code lock.wait(200)} re-check loop —
 * the exact shape of the #197 wedge birth: a virtual thread's {@code Object.wait} unmounts only if
 * the JEP 491 preempt-freeze succeeds, and the failure fallback parks the <b>carrier</b> inside the
 * VM with no ForkJoinPool compensation (RCA: lode/reports/2026-07-18-197-wedge-birth-rca.md; fixed
 * for {@code Mempool.awaitChange} in {@code 6ca149ab4}). The wait must park via a {@code
 * ReentrantLock}/{@code Condition} (LockSupport — the designed virtual-thread yield point) while
 * preserving the take/wake, 200 ms shutdown re-poll, and interrupt semantics.
 */
final class Regression_197_leios_offerqueue_carrier_pinning {

  private static byte[] hash(int n) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    return h;
  }

  /** Poll {@code waiter} until it is parked inside {@code OfferQueue.takeFreshest}. */
  private static StackTraceElement[] awaitParkedInTake(Thread waiter) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (System.nanoTime() < deadline) {
      Thread.State s = waiter.getState();
      if (s == Thread.State.WAITING || s == Thread.State.TIMED_WAITING) {
        StackTraceElement[] stack = waiter.getStackTrace();
        for (StackTraceElement e : stack) {
          if (e.getClassName().endsWith("OfferQueue") && e.getMethodName().equals("takeFreshest")) {
            return stack;
          }
        }
      }
      Thread.sleep(10);
    }
    throw new AssertionError("waiter never parked inside OfferQueue.takeFreshest");
  }

  /** The #197 birth primitive: no frame of the parked stack may be {@code Object.wait}. */
  private static void assertNoMonitorWait(StackTraceElement[] stack) {
    for (StackTraceElement e : stack) {
      if (e.getClassName().equals("java.lang.Object") && e.getMethodName().startsWith("wait")) {
        throw new AssertionError(
            "OfferQueue.takeFreshest blocked in Object.wait on a virtual thread — the #197"
                + " carrier-pinning primitive. Stack:\n"
                + java.util.Arrays.toString(stack));
      }
    }
  }

  @Test
  @Timeout(30)
  @DisplayName("#197: an idle takeFreshest parks via LockSupport and wakes on add")
  void takeFreshestParksWithoutMonitorWaitAndWakesOnAdd() throws Exception {
    LeiosFollow.OfferQueue queue = new LeiosFollow.OfferQueue(() -> true);

    CompletableFuture<Offer> got = new CompletableFuture<>();
    Thread fetcher =
        Thread.ofVirtual().name("test-leios-fetch").start(() -> got.complete(queue.takeFreshest()));

    StackTraceElement[] stack = awaitParkedInTake(fetcher);
    assertNoMonitorWait(stack);

    queue.add(new Offer(5, hash(1), 100)); // an announced EB must release the fetch worker
    Offer taken = got.get(5, TimeUnit.SECONDS);
    assertEquals(5, taken.slot(), "the freshly announced offer is taken");
  }

  @Test
  @Timeout(30)
  @DisplayName("#197: shutdown (running=false) still ends an idle takeFreshest within a re-poll")
  void takeFreshestShutdownRepollPreserved() throws Exception {
    AtomicBoolean running = new AtomicBoolean(true);
    LeiosFollow.OfferQueue queue = new LeiosFollow.OfferQueue(running::get);

    CompletableFuture<Offer> got = new CompletableFuture<>();
    Thread fetcher =
        Thread.ofVirtual()
            .name("test-leios-fetch-shutdown")
            .start(() -> got.complete(queue.takeFreshest()));
    awaitParkedInTake(fetcher);

    running.set(false); // no signal — the 200 ms re-poll must notice shutdown on its own
    assertNull(got.get(5, TimeUnit.SECONDS), "an idle take ends promptly once running() is false");
  }

  @Test
  @Timeout(30)
  @DisplayName("#197: interrupting a parked takeFreshest returns null promptly, flag restored")
  void takeFreshestInterruptPreserved() throws Exception {
    LeiosFollow.OfferQueue queue = new LeiosFollow.OfferQueue(() -> true);

    CompletableFuture<Offer> got = new CompletableFuture<>();
    CompletableFuture<Boolean> interrupted = new CompletableFuture<>();
    Thread fetcher =
        Thread.ofVirtual()
            .name("test-leios-fetch-interrupt")
            .start(
                () -> {
                  Offer taken = queue.takeFreshest();
                  interrupted.complete(Thread.currentThread().isInterrupted());
                  got.complete(taken);
                });
    awaitParkedInTake(fetcher);

    fetcher.interrupt();
    assertNull(got.get(5, TimeUnit.SECONDS), "interrupt ends the take with null (shutdown path)");
    assertTrue(interrupted.get(5, TimeUnit.SECONDS), "interrupt flag restored for the caller");
  }
}
