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
package com.zw3rk.bean.storage;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * #197 same-class sweep — ChainDb's remaining <b>monitor waits</b> must never block a virtual
 * thread in {@code Object.wait}.
 *
 * <p>The #197 wedge-birth RCA (lode/reports/2026-07-18-197-wedge-birth-rca.md) proved that a
 * virtual thread's {@code Object.wait} unmounts only when the JEP 491 preempt-freeze succeeds; on
 * failure the fallback parks the <b>carrier</b> inside the VM with no ForkJoinPool compensation —
 * enough simultaneous failures capture the whole scheduler and freeze every peer at once (proven
 * live on the preprod producer via {@code Mempool.awaitChange}; fixed by the Condition pattern in
 * commit {@code 6ca149ab4}). {@code ChainDb.awaitTipChange} was already off the monitor (PERF-15);
 * this regression pins the same invariant for the three waits the RCA flagged as same-class
 * follow-ups, all reachable from virtual threads (the follow/adoption consume threads in
 * NodeFollower/MultiPeerFollower are {@code Thread.ofVirtual}):
 *
 * <ul>
 *   <li>the {@code addBlock} backlog valve ({@code awaitBacklogRoom}),
 *   <li>the trusted deep re-anchor's settle fence ({@code awaitSettleQuiescent}, the #183 path),
 *   <li>the {@code awaitSettled} quiescence barrier.
 * </ul>
 *
 * <p>(The settler's own park in {@code settleLoop} stays a monitor wait by design — it runs
 * exclusively on the dedicated {@code chaindb-settler} <em>platform</em> thread, which JEP 491
 * pinning cannot affect.)
 */
final class Regression_197_chaindb_monitor_waits_carrier_pinning {

  private static byte[] hash(int n) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    h[30] = (byte) (n >> 8);
    return h;
  }

  private static ChainDb.Block block(int n) {
    return new ChainDb.Block(
        n,
        100L * n,
        hash(n),
        n == 0 ? new byte[0] : hash(n - 1),
        new byte[] {(byte) (n + 100)},
        new byte[] {(byte) n});
  }

  /**
   * Poll {@code waiter} until it is blocked inside a ChainDb method named {@code method}, then
   * return that stack. Fails the test if it never parks there.
   */
  private static StackTraceElement[] awaitParkedIn(Thread waiter, String method) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (System.nanoTime() < deadline) {
      Thread.State s = waiter.getState();
      if (s == Thread.State.WAITING || s == Thread.State.TIMED_WAITING) {
        StackTraceElement[] stack = waiter.getStackTrace();
        for (StackTraceElement e : stack) {
          if (e.getClassName().endsWith(".ChainDb") && e.getMethodName().equals(method)) {
            return stack;
          }
        }
      }
      Thread.sleep(10);
    }
    throw new AssertionError("waiter never parked inside ChainDb." + method);
  }

  /** The #197 birth primitive: no frame of the parked stack may be {@code Object.wait}. */
  private static void assertNoMonitorWait(StackTraceElement[] stack, String site) {
    for (StackTraceElement e : stack) {
      if (e.getClassName().equals("java.lang.Object") && e.getMethodName().startsWith("wait")) {
        throw new AssertionError(
            site
                + " blocked in Object.wait on a virtual thread — the #197 carrier-pinning"
                + " primitive (an uncompensated VM-level carrier park on JEP 491 preempt-freeze"
                + " failure). Stack:\n"
                + java.util.Arrays.toString(stack));
      }
    }
  }

  /** A settle appender whose FIRST append blocks until released; later appends pass through. */
  private static ChainDb.SettleAppender latched(
      ImmutableDb immutable, CountDownLatch entered, CountDownLatch release) {
    return (bn, sl, h, hd, bd) -> {
      entered.countDown();
      try {
        release.await();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      immutable.append(bn, sl, h, hd, bd, false);
    };
  }

  @Test
  @Timeout(60)
  void backlogValveParksWithoutMonitorWaitAndResumesOnDrain(@TempDir Path dir) throws Exception {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    // k=0: everything past the newest block wants to settle; the latched appender wedges the
    // settler inside its first disk append, so the volatile backlog grows past the high-watermark.
    ChainDb db = new ChainDb(immutable, 0, latched(immutable, entered, release));
    try {
      for (int i = 0; i <= ChainDb.MAX_SETTLE_BACKLOG; i++) {
        assertTrue(db.addBlock(block(i)), "addBlock " + i);
      }
      assertTrue(entered.await(5, TimeUnit.SECONDS), "settler must be wedged mid-append");

      // The next producer add must park on the backlog valve — on a virtual thread, exactly like
      // the follow/adoption consume threads that call addBlock in production.
      CompletableFuture<Boolean> added = new CompletableFuture<>();
      int next = ChainDb.MAX_SETTLE_BACKLOG + 1;
      Thread producer =
          Thread.ofVirtual().name("test-follow-adopt").start(() -> added.complete(db.addBlock(block(next))));

      StackTraceElement[] stack = awaitParkedIn(producer, "awaitBacklogRoom");
      assertNoMonitorWait(stack, "ChainDb.awaitBacklogRoom");
      assertFalse(added.isDone(), "producer stays parked while the backlog is over the watermark");

      // Wake/resume semantics preserved: draining the backlog releases the parked producer.
      release.countDown();
      assertTrue(added.get(30, TimeUnit.SECONDS), "parked addBlock proceeds once the settler drains");
    } finally {
      release.countDown();
      db.close();
    }
  }

  @Test
  @Timeout(60)
  void backlogValveInterruptProceedsSoftCap(@TempDir Path dir) throws Exception {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ChainDb db = new ChainDb(immutable, 0, latched(immutable, entered, release));
    try {
      for (int i = 0; i <= ChainDb.MAX_SETTLE_BACKLOG; i++) {
        assertTrue(db.addBlock(block(i)), "addBlock " + i);
      }
      assertTrue(entered.await(5, TimeUnit.SECONDS), "settler must be wedged mid-append");

      CompletableFuture<Boolean> added = new CompletableFuture<>();
      CompletableFuture<Boolean> interrupted = new CompletableFuture<>();
      int next = ChainDb.MAX_SETTLE_BACKLOG + 1;
      Thread producer =
          Thread.ofVirtual()
              .name("test-follow-adopt-interrupt")
              .start(
                  () -> {
                    boolean ok = db.addBlock(block(next));
                    interrupted.complete(Thread.currentThread().isInterrupted());
                    added.complete(ok);
                  });
      awaitParkedIn(producer, "awaitBacklogRoom");

      // The cap is soft: an interrupt makes the producer proceed (add anyway), flag restored.
      producer.interrupt();
      assertTrue(added.get(10, TimeUnit.SECONDS), "interrupted producer proceeds (soft cap)");
      assertTrue(interrupted.get(10, TimeUnit.SECONDS), "interrupt flag restored for the caller");
    } finally {
      release.countDown();
      db.close();
    }
  }

  @Test
  @Timeout(60)
  void deepReanchorSettleFenceParksWithoutMonitorWait(@TempDir Path dir) throws Exception {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ChainDb db = new ChainDb(immutable, 2, latched(immutable, entered, release)); // k=2
    try {
      for (int i = 0; i < 5; i++) {
        assertTrue(db.addBlock(block(i)), "addBlock " + i);
      }
      assertTrue(entered.await(5, TimeUnit.SECONDS), "a settle must be in flight");

      // A trusted deep re-anchor (#183) waits for the in-flight settle to clear — on the follow
      // engine's virtual thread in production (ReorgCoordinator → switchToFork/rollbackTo).
      CompletableFuture<Boolean> rolled = new CompletableFuture<>();
      Thread reanchor =
          Thread.ofVirtual()
              .name("test-deep-reanchor")
              .start(() -> rolled.complete(db.rollbackTo(hash(4), true)));

      StackTraceElement[] stack = awaitParkedIn(reanchor, "awaitSettleQuiescent");
      assertNoMonitorWait(stack, "ChainDb.awaitSettleQuiescent");
      assertFalse(rolled.isDone(), "re-anchor stays fenced while the settle is in flight");

      // Wake semantics preserved: the settle completing releases the fence and the roll succeeds.
      release.countDown();
      assertTrue(rolled.get(30, TimeUnit.SECONDS), "deep re-anchor proceeds once quiescent");
    } finally {
      release.countDown();
      db.close();
    }
  }

  @Test
  @Timeout(60)
  void awaitSettledParksWithoutMonitorWait(@TempDir Path dir) throws Exception {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ChainDb db = new ChainDb(immutable, 2, latched(immutable, entered, release)); // k=2
    try {
      for (int i = 0; i < 6; i++) {
        assertTrue(db.addBlock(block(i)), "addBlock " + i);
      }
      assertTrue(entered.await(5, TimeUnit.SECONDS), "a settle must be in flight (backlog held)");

      CompletableFuture<Void> settled = new CompletableFuture<>();
      Thread barrier =
          Thread.ofVirtual()
              .name("test-await-settled")
              .start(
                  () -> {
                    db.awaitSettled();
                    settled.complete(null);
                  });

      StackTraceElement[] stack = awaitParkedIn(barrier, "awaitSettled");
      assertNoMonitorWait(stack, "ChainDb.awaitSettled");

      // Wake semantics preserved: the barrier returns once the backlog is drained to <= k.
      release.countDown();
      settled.get(30, TimeUnit.SECONDS);
    } finally {
      release.countDown();
      db.close();
    }
  }
}
