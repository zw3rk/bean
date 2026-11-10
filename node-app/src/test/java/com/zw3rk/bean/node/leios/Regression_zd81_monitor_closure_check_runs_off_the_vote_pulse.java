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
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * ZD81: the MONITOR closure check runs on its own bounded worker, so a check that blocks does not
 * delay the vote pulse (which only {@link MonitorCheckWorker#submit enqueues}).
 */
final class Regression_zd81_monitor_closure_check_runs_off_the_vote_pulse {

  /** (+) A check that blocks does not delay the next submit, and the next check still runs. */
  @Test
  void aBlockedCheckDoesNotDelayTheNextSubmitOrTheNextRbsCheck() throws Exception {
    try (MonitorCheckWorker worker = new MonitorCheckWorker(4)) {
      CountDownLatch release = new CountDownLatch(1);
      CountDownLatch firstRunning = new CountDownLatch(1);
      AtomicInteger ran = new AtomicInteger();
      assertTrue(
          worker.submit(
              () -> {
                firstRunning.countDown();
                try {
                  release.await();
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
                ran.incrementAndGet();
              }));
      assertTrue(firstRunning.await(5, TimeUnit.SECONDS));
      // The "pulse" keeps going: submitting while the first check blocks returns at once.
      assertTimeoutPreemptively(
          Duration.ofSeconds(2), () -> assertTrue(worker.submit(ran::incrementAndGet)));
      assertEquals(0, ran.get(), "nothing finished while the first check is blocked");
      release.countDown();
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (worker.completed() < 2 && System.nanoTime() < deadline) {
        Thread.sleep(5);
      }
      assertEquals(2, ran.get());
    }
  }

  /** (-) A full queue drops the check and counts it; submit still returns at once. */
  @Test
  void aFullQueueDropsAndCountsInsteadOfBlocking() throws Exception {
    try (MonitorCheckWorker worker = new MonitorCheckWorker(1)) {
      CountDownLatch release = new CountDownLatch(1);
      CountDownLatch running = new CountDownLatch(1);
      worker.submit(
          () -> {
            running.countDown();
            try {
              release.await();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          });
      assertTrue(running.await(5, TimeUnit.SECONDS));
      assertTrue(worker.submit(() -> {}), "one waits in the queue");
      assertTimeoutPreemptively(
          Duration.ofSeconds(2),
          () -> {
            assertFalse(worker.submit(() -> {}), "the next is dropped");
            assertFalse(worker.submit(() -> {}));
          });
      assertEquals(2, worker.dropped());
      release.countDown();
    }
  }

  /** A check that throws neither kills the worker nor the submitter. */
  @Test
  void aThrowingCheckDoesNotStopTheWorker() throws Exception {
    try (MonitorCheckWorker worker = new MonitorCheckWorker(4)) {
      AtomicInteger ran = new AtomicInteger();
      worker.submit(
          () -> {
            throw new IllegalStateException("boom");
          });
      worker.submit(ran::incrementAndGet);
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (ran.get() < 1 && System.nanoTime() < deadline) {
        Thread.sleep(5);
      }
      assertEquals(1, ran.get());
    }
  }
}
