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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * T126: {@code close()} must account every accepted task — a task queued while the drain is stuck
 * (past the join bound) is reaped into {@code dropped()} instead of sitting queued forever,
 * unrunnable and uncounted.
 */
final class Regression_t126_async_forge_telemetry_close_reaps_stranded_tasks {

  @Test
  @Timeout(60)
  void closeCountsTasksStrandedBehindAStuckDrain() throws Exception {
    AsyncForgeTelemetry telemetry = new AsyncForgeTelemetry(2);
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger ran = new AtomicInteger();
    telemetry.submit(
        () -> {
          entered.countDown();
          try {
            release.await();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });
    assertTrue(entered.await(10, TimeUnit.SECONDS), "drain takes the blocking task");
    telemetry.submit(ran::incrementAndGet);
    telemetry.submit(ran::incrementAndGet);
    telemetry.close(); // join times out; the reap must count the two stranded tasks
    assertEquals(2, telemetry.dropped());
    assertEquals(0, ran.get(), "stranded tasks never ran");
    release.countDown();
  }

  @Test
  void queuedWorkStillFlushesThroughClose() {
    AsyncForgeTelemetry telemetry = new AsyncForgeTelemetry(16);
    AtomicInteger ran = new AtomicInteger();
    for (int i = 0; i < 10; i++) {
      telemetry.submit(ran::incrementAndGet);
    }
    telemetry.close();
    assertEquals(10, ran.get());
    assertEquals(0, telemetry.dropped());
  }
}
