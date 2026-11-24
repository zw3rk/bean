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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.FullNodeMain.ShutdownStep;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * SIGINT-after-fold: the {@code node-shutdown} hook's checkpoint steps (seal, UTxO persistUpTo,
 * ledger checkpoint) must be time-bounded. After a full ledger fold the periodic loop may still
 * hold the sink/nonce monitor in a long fold, and the old unbounded runner waited on that monitor
 * forever — SIGINT was not honoured for 180 s, then 600 s (SIGKILL rc=137). The checkpoint files
 * are all atomic tmp+rename publishes, so abandoning a stuck re-write keeps the last complete
 * bundle; the store closes still run unbounded after it (durability).
 */
final class FullNodeMainBoundedShutdownStepsTest {

  @Test
  void aBlockedCheckpointStepTimesOutButLaterStepsStillRun() {
    // A step parked on a latch stands in for a checkpoint step blocked on the sink/nonce
    // monitor after a full fold. The bounded runner must give up on it within the per-step
    // bound and still run the steps after it — the whole call stays far inside any grace
    // window instead of hanging the hook thread.
    CountDownLatch release = new CountDownLatch(1);
    AtomicBoolean laterRan = new AtomicBoolean();
    int failed =
        assertTimeoutPreemptively(
            Duration.ofSeconds(30),
            () ->
                FullNodeMain.runBoundedShutdownSteps(
                    List.of(
                        new ShutdownStep(
                            "stuck checkpoint",
                            () -> {
                              try {
                                release.await();
                              } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                              }
                            }),
                        new ShutdownStep("later step", () -> laterRan.set(true))),
                    Duration.ofSeconds(2)));
    assertEquals(1, failed, "the timed-out step is counted, not propagated");
    assertTrue(laterRan.get(), "steps after a timed-out step must still run");
  }

  @Test
  void aCleanBoundedRunKeepsOrderAndReportsNoFailures() {
    StringBuilder order = new StringBuilder();
    int failed =
        assertTimeoutPreemptively(
            Duration.ofSeconds(30),
            () ->
                FullNodeMain.runBoundedShutdownSteps(
                    List.of(
                        new ShutdownStep("seal", () -> order.append('1')),
                        new ShutdownStep("persistUpTo", () -> order.append('2')),
                        new ShutdownStep("ledger", () -> order.append('3'))),
                    Duration.ofSeconds(10)));
    assertEquals(0, failed);
    assertEquals("123", order.toString(), "steps run in the listed order");
  }

  @Test
  void anErrorInOneBoundedStepStillRunsTheRest() {
    AtomicBoolean last = new AtomicBoolean();
    int failed =
        assertTimeoutPreemptively(
            Duration.ofSeconds(30),
            () ->
                FullNodeMain.runBoundedShutdownSteps(
                    List.of(
                        new ShutdownStep(
                            "boom",
                            () -> {
                              throw new IllegalStateException("boom");
                            }),
                        new ShutdownStep("last", () -> last.set(true))),
                    Duration.ofSeconds(10)));
    assertEquals(1, failed);
    assertTrue(last.get());
  }
}
