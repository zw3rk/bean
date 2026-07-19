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
package com.zw3rk.bean.index.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.InMemoryBlockStore;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * #197 same-class sweep — {@code InMemoryBlockStore.awaitBlockByHeight} must never block a virtual
 * thread in {@code Object.wait}.
 *
 * <p>The Ogmios WebSocket firehose serves one <em>virtual</em> thread per connection ({@code
 * OgmiosWebSocketServer} uses {@code Executors.newVirtualThreadPerTaskExecutor()}), and each
 * connection following the live tip parks in {@code awaitBlockByHeight} — which was a timed {@code
 * Object.wait} on the store's monitor. Per the #197 wedge-birth RCA
 * (lode/reports/2026-07-18-197-wedge-birth-rca.md), a virtual thread's {@code Object.wait} unmounts
 * only if the JEP 491 preempt-freeze succeeds; the failure fallback parks the <b>carrier</b> inside
 * the VM with no ForkJoinPool compensation, so enough simultaneous waiters (many idle firehose
 * connections at the tip) can capture the indexer JVM's whole scheduler. The wait must park via a
 * {@code ReentrantLock}/{@code Condition} (LockSupport), preserving the wake-on-put, timeout and
 * interrupt semantics — the same fix as {@code Mempool.awaitChange} ({@code 6ca149ab4}).
 */
final class Regression_197_inmemory_blockstore_carrier_pinning {

  private static byte[] hash(int n) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    return h;
  }

  /** Poll {@code waiter} until it is parked inside {@code awaitBlockByHeight}. */
  private static StackTraceElement[] awaitParked(Thread waiter) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (System.nanoTime() < deadline) {
      Thread.State s = waiter.getState();
      if (s == Thread.State.WAITING || s == Thread.State.TIMED_WAITING) {
        StackTraceElement[] stack = waiter.getStackTrace();
        for (StackTraceElement e : stack) {
          if (e.getClassName().endsWith(".InMemoryBlockStore")
              && e.getMethodName().equals("awaitBlockByHeight")) {
            return stack;
          }
        }
      }
      Thread.sleep(10);
    }
    throw new AssertionError("waiter never parked inside InMemoryBlockStore.awaitBlockByHeight");
  }

  /** The #197 birth primitive: no frame of the parked stack may be {@code Object.wait}. */
  private static void assertNoMonitorWait(StackTraceElement[] stack) {
    for (StackTraceElement e : stack) {
      if (e.getClassName().equals("java.lang.Object") && e.getMethodName().startsWith("wait")) {
        throw new AssertionError(
            "awaitBlockByHeight blocked in Object.wait on a virtual thread — the #197"
                + " carrier-pinning primitive. Stack:\n"
                + java.util.Arrays.toString(stack));
      }
    }
  }

  @Test
  @Timeout(30)
  @DisplayName("#197: awaitBlockByHeight parks via LockSupport and wakes on put")
  void awaitBlockByHeightParksWithoutMonitorWaitAndWakesOnPut() throws Exception {
    InMemoryBlockStore store = new InMemoryBlockStore(8);
    byte[] block1 = {1, 2, 3};

    CompletableFuture<Optional<byte[]>> got = new CompletableFuture<>();
    Thread firehose =
        Thread.ofVirtual()
            .name("test-ogmios-firehose")
            .start(() -> got.complete(store.awaitBlockByHeight(1, 10_000)));

    StackTraceElement[] stack = awaitParked(firehose);
    assertNoMonitorWait(stack);

    store.put(1, hash(1), block1); // the freshly ingested block must release the firehose
    Optional<byte[]> served = got.get(5, TimeUnit.SECONDS);
    assertTrue(served.isPresent(), "waiter released by the put signal");
    assertArrayEquals(block1, served.get(), "the awaited block is served");
  }

  @Test
  @Timeout(30)
  @DisplayName("#197: awaitBlockByHeight still times out empty (the firehose re-asks)")
  void awaitBlockByHeightTimeoutPreserved() throws Exception {
    InMemoryBlockStore store = new InMemoryBlockStore(8);
    CompletableFuture<Optional<byte[]>> got = new CompletableFuture<>();
    Thread firehose =
        Thread.ofVirtual()
            .name("test-ogmios-firehose-timeout")
            .start(() -> got.complete(store.awaitBlockByHeight(1, 200)));
    assertTrue(got.get(10, TimeUnit.SECONDS).isEmpty(), "timeout returns empty (loop-and-re-ask)");
  }

  @Test
  @Timeout(30)
  @DisplayName("#197: interrupting a parked awaitBlockByHeight returns empty, flag restored")
  void awaitBlockByHeightInterruptPreserved() throws Exception {
    InMemoryBlockStore store = new InMemoryBlockStore(8);
    CompletableFuture<Optional<byte[]>> got = new CompletableFuture<>();
    CompletableFuture<Boolean> interrupted = new CompletableFuture<>();
    Thread firehose =
        Thread.ofVirtual()
            .name("test-ogmios-firehose-interrupt")
            .start(
                () -> {
                  Optional<byte[]> served = store.awaitBlockByHeight(1, 30_000);
                  interrupted.complete(Thread.currentThread().isInterrupted());
                  got.complete(served);
                });
    awaitParked(firehose);
    firehose.interrupt();
    assertTrue(got.get(5, TimeUnit.SECONDS).isEmpty(), "interrupt returns empty promptly");
    assertTrue(interrupted.get(5, TimeUnit.SECONDS), "interrupt flag restored for the caller");
  }
}
