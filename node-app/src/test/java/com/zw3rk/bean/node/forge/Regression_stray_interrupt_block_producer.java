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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.SlotClock;
import com.zw3rk.bean.ledger.conway.ConwayProtocolParams;
import com.zw3rk.bean.node.LatencyStats;
import com.zw3rk.bean.node.StrayInterrupt;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The {@code block-producer} loop survives a stray interrupt (2026-11-21, lode/postmortem/
 * 2026-11-21-lsm-shared-arena-close-interrupts-reader.md). Before the fix an interrupt in its
 * boundary wait made the loop {@code return}, and one in its error-path back-off made it {@code
 * break}: the node kept running and never forged again, with no log line. Nothing in bean
 * interrupts the producer before a shutdown; it stops through {@code running}. The loop is driven
 * here with no pools: one {@code mayForge} call per slot is the observable tick.
 */
final class Regression_stray_interrupt_block_producer {

  private static final Duration SLOT = Duration.ofMillis(100);

  private static void await(BooleanSupplier cond, long millis, String what)
      throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofMillis(millis).toNanos();
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("not within " + millis + " ms: " + what);
      }
      Thread.sleep(5);
    }
  }

  private static Thread producer(Path dir, BooleanSupplier mayForge, AtomicBoolean running) {
    return ProducerService.runConsolidated(
        List.of(),
        "preview",
        new SlotClock(Instant.now(), SLOT),
        mayForge,
        null,
        false,
        0L,
        new LatencyStats(),
        dir.resolve("forge-metrics.csv"),
        10,
        ConwayProtocolParams.MAX_BLOCK_BODY_SIZE,
        null,
        running::get,
        null);
  }

  /** An interrupt in the wait for the next slot boundary: the loop goes on to the next slots. */
  @Test
  @Timeout(30)
  void theProducerSurvivesAnInterruptInItsBoundaryWait(@TempDir Path dir) throws Exception {
    AtomicInteger slots = new AtomicInteger();
    AtomicBoolean running = new AtomicBoolean(true);
    Thread loop =
        producer(
            dir,
            () -> {
              slots.incrementAndGet();
              return true;
            },
            running);
    try {
      await(() -> slots.get() >= 2, 5_000, "the producer evaluates slots");
      long absorbed = StrayInterrupt.count(ProducerService.PRODUCER_THREAD_NAME);
      // The pass is microseconds and the wait ~100 ms, so the interrupt lands in the wait.
      loop.interrupt();
      int atInterrupt = slots.get();
      await(
          () -> slots.get() >= atInterrupt + 3,
          5_000,
          "block-producer keeps evaluating slots after a stray interrupt");
      assertTrue(loop.isAlive(), "block-producer is still running");
      assertEquals(
          absorbed + 1,
          StrayInterrupt.count(ProducerService.PRODUCER_THREAD_NAME),
          "the stray interrupt was counted (and logged)");
    } finally {
      running.set(false);
      loop.join(5_000);
    }
    assertFalse(loop.isAlive(), "running=false stops the producer within a slot");
  }

  /**
   * An interrupt in the error-path back-off (a slot whose pass threw sleeps to the next boundary):
   * the loop goes on to the next slots.
   */
  @Test
  @Timeout(30)
  void theProducerSurvivesAnInterruptInItsErrorBackoff(@TempDir Path dir) throws Exception {
    AtomicInteger slots = new AtomicInteger();
    AtomicBoolean running = new AtomicBoolean(true);
    Thread loop =
        producer(
            dir,
            () -> {
              slots.incrementAndGet();
              throw new IllegalStateException("every slot fails (test)");
            },
            running);
    try {
      await(() -> slots.get() >= 2, 5_000, "the producer evaluates slots");
      long absorbed = StrayInterrupt.count(ProducerService.PRODUCER_THREAD_NAME);
      loop.interrupt(); // lands in the error-path sleep to the next boundary
      int atInterrupt = slots.get();
      await(
          () -> slots.get() >= atInterrupt + 3,
          5_000,
          "block-producer keeps evaluating slots after an interrupt in its back-off");
      assertTrue(loop.isAlive(), "block-producer is still running");
      assertEquals(
          absorbed + 1,
          StrayInterrupt.count(ProducerService.PRODUCER_THREAD_NAME),
          "the stray interrupt was counted (and logged)");
    } finally {
      running.set(false);
      loop.join(5_000);
    }
    assertFalse(loop.isAlive(), "running=false stops the producer");
  }
}
