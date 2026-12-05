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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(15)
final class LeiosPrefetchAndRepairRegressionTest {
  @Test
  void peerTimeoutSkipsDialReleasesGlobalPermitAndAllowsRetry() throws Exception {
    CountDownLatch firstStarted = new CountDownLatch(1);
    CountDownLatch releaseFirst = new CountDownLatch(1);
    AtomicInteger calls = new AtomicInteger();
    byte[] first = {1};
    byte[] second = {2};
    try (var pool = new LeiosClosurePrefetchPool(
        (slot, hash) -> {
          calls.incrementAndGet();
          if (hash[0] == 1) {
            firstStarted.countDown();
            try {
              if (!releaseFirst.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("first fetch was not released");
              }
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
              return false;
            }
          }
          return true;
        }, null, "peer", 2, 1)) {
      try {
        pool.schedule(1, first);
        assertTrue(firstStarted.await(5, TimeUnit.SECONDS));
        pool.schedule(2, second);
        await(() -> !pool.joinInFlight(second));
        assertEquals(1, calls.get(), "timed-out peer permit must never allow a dial");
        assertEquals(1, pool.started());
        assertEquals(1, pool.skippedAtBound());
      } finally {
        releaseFirst.countDown();
      }
      await(() -> !pool.joinInFlight(first));
      pool.schedule(2, second);
      await(() -> pool.succeeded() == 2);
      assertEquals(2, calls.get(), "skipped EB remains retryable");
      // Both global permits must have been returned, not just the first fetch's permit.
      var field = LeiosClosurePrefetchPool.class.getDeclaredField("globalSlots");
      field.setAccessible(true);
      assertEquals(2, ((java.util.concurrent.Semaphore) field.get(pool)).availablePermits());
    }
  }

  @Test
  void noPeerKeyStillAllowsFetch() throws Exception {
    try (var pool = new LeiosClosurePrefetchPool((slot, hash) -> true, null, null, 1, 1)) {
      pool.schedule(1, new byte[] {1});
      await(() -> pool.succeeded() == 1);
      assertEquals(1, pool.started());
      assertEquals(0, pool.skippedAtBound());
    }
  }

  @Test
  void failedMarkerWriteKeepsFaultUntilDurableRetry(@TempDir Path temp) throws Exception {
    Path db = temp.resolve("db");
    Files.writeString(db, "not a directory");
    AtomicInteger requests = new AtomicInteger();
    try (var repair = new LeiosClosureRepair(
        (slot, hash) -> true,
        (slot, hash, point) -> {
          requests.incrementAndGet();
          return LeiosRefoldMarker.request(db, "recovered closure");
        })) {
      repair.conceded(10, new byte[32], null);
      repair.runOnce();
      assertEquals(1, repair.pending());
      assertEquals(0, repair.recovered());
      assertFalse(repair.refoldRequested());
      assertFalse(LeiosRefoldMarker.present(db));
      Files.delete(db);
      repair.runOnce();
      assertEquals(0, repair.pending());
      assertEquals(1, repair.recovered());
      assertTrue(repair.refoldRequested());
      assertTrue(LeiosRefoldMarker.present(db));
      repair.conceded(11, new byte[32], null);
      repair.runOnce();
      assertEquals(2, repair.recovered());
      assertEquals(2, requests.get(), "one failed request and one durable success");
    }
  }

  private static void await(BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
      Thread.sleep(10);
    }
    assertTrue(condition.getAsBoolean(), "condition did not complete within five seconds");
  }
}
