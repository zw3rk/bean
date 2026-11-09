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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * SEC-D-2: {@link ChainDb#close} drains the whole beyond-{@code k} backlog, and a transient settle
 * failure in that close drain is retried (bounded backoff) instead of aborting the drain on the
 * first failure — every beyond-{@code k} block still lands durably and {@code close} returns
 * cleanly.
 */
final class ChainDbCloseDrainRetryTest {

  private static byte[] hash(int n) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    h[30] = (byte) (n >> 8);
    return h;
  }

  private static ChainDb.Block block(int n) {
    byte[] prev = n == 0 ? new byte[0] : hash(n - 1);
    return new ChainDb.Block(
        n, 100L * n, hash(n), prev, new byte[] {(byte) (n + 100)}, new byte[] {(byte) n});
  }

  /**
   * Wait until {@code closer} is parked joining the settler: {@link ChainDb#close} sets {@code
   * closed} before the join, so from here on the settler's next settle runs in the close drain
   * (same stack-polling posture as the close-sync regression).
   */
  private static void awaitCloseJoining(Thread closer) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (System.nanoTime() < deadline) {
      for (StackTraceElement frame : closer.getStackTrace()) {
        if (frame.getClassName().equals("java.lang.Thread")
            && frame.getMethodName().equals("join")) {
          return;
        }
      }
      Thread.sleep(1);
    }
    fail("close did not reach its settler join");
  }

  @Test
  @Timeout(30)
  void closeDrainRetriesAFailingSettleAndSettlesEveryBeyondKBlock(@TempDir Path dir)
      throws Exception {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    int k = 2;
    int n = 5;
    CountDownLatch enteredFirst = new CountDownLatch(1);
    CountDownLatch holdFirst = new CountDownLatch(1);
    AtomicInteger attempts = new AtomicInteger();
    // Attempt 1 parks inside the first settle (block 0) so the test can close() with the fragment
    // still past k. Attempt 2 — the close drain's first settle — fails once; every later attempt
    // settles normally.
    ChainDb.SettleAppender failOnce =
        (bn, sl, h, hd, bd) -> {
          int attempt = attempts.incrementAndGet();
          if (attempt == 1) {
            enteredFirst.countDown();
            try {
              holdFirst.await();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
              return;
            }
          } else if (attempt == 2) {
            throw new RuntimeException("injected close-drain failure");
          }
          immutable.append(bn, sl, h, hd, bd);
        };
    ChainDb db = new ChainDb(immutable, k, failOnce);
    Thread closer = null;
    try {
      for (int i = 0; i < n; i++) {
        assertTrue(db.addBlock(block(i)), "addBlock returns at once, without waiting on a settle");
      }
      assertTrue(enteredFirst.await(5, TimeUnit.SECONDS), "settler parked in the first append");
      assertTrue(immutable.tip().isEmpty(), "nothing settled while the first append is held");

      AtomicReference<Throwable> closeFailure = new AtomicReference<>();
      closer =
          Thread.ofPlatform()
              .name("chaindb-close-drain-retry")
              .start(
                  () -> {
                    try {
                      db.close();
                    } catch (Throwable t) {
                      closeFailure.compareAndSet(null, t);
                    }
                  });
      awaitCloseJoining(closer);
      holdFirst.countDown();
      closer.join(10_000);
      assertFalse(closer.isAlive(), "close returned");
      assertNull(closeFailure.get(), "close must not throw: the drain retries the failure");

      // Every beyond-k block settled; the last k stayed volatile. db.close() closed the store, so
      // the durable result is read back through a fresh ImmutableDb on the same directory.
      try (ImmutableDb reopened = new ImmutableDb(dir.resolve("immutable"))) {
        assertEquals(
            n - 1 - k, reopened.tip().orElseThrow().blockNo(), "0..n-1-k settled on close");
        for (int i = 0; i <= n - 1 - k; i++) {
          assertTrue(reopened.get(hash(i)).isPresent(), "block " + i + " is durable after close");
        }
      }
      assertEquals(4, attempts.get(), "block 0, failed block 1, retried block 1, block 2");
      assertFalse(db.isSettlerAlive(), "the settler thread must be stopped after close (no leak)");
    } finally {
      holdFirst.countDown(); // unblock the settler on any early failure
      if (closer != null) {
        closer.join(10_000);
      } else {
        db.close();
      }
    }
  }
}
