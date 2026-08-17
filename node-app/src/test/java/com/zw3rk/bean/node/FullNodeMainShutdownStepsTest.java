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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.FullNodeMain.ShutdownStep;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * A-MED-22: the {@code node-shutdown} hook isolates each step. It used to run five failure-capable
 * steps unguarded, so a transient {@code persistUpTo} throw (the very failure the periodic
 * checkpoint path guards and retries) killed the hook thread and {@code chainDb.close()}, {@code
 * ebTxStore.close()} and {@code rawUtxo.close()} never ran — an unclean ImmutableDb close, an
 * unflushed last-k sidecar and #193 EB sidecar, and a staler resume on the next boot.
 */
final class FullNodeMainShutdownStepsTest {

  @Test
  void aFailingCheckpointStepDoesNotSkipTheStoreCloses() {
    // (−) the exact live sequence: the UTxO-overlay checkpoint throws, and the three closes after
    // it must still run.
    AtomicBoolean rawUtxoClosed = new AtomicBoolean();
    AtomicBoolean ebTxStoreClosed = new AtomicBoolean();
    AtomicBoolean chainDbClosed = new AtomicBoolean();
    int failed =
        FullNodeMain.runIsolatedShutdownSteps(
            List.of(
                new ShutdownStep(
                    "final UTxO-overlay checkpoint",
                    () -> {
                      throw new IllegalStateException("persistUpTo: transient flush failure");
                    }),
                new ShutdownStep("close raw UTxO store", () -> rawUtxoClosed.set(true)),
                new ShutdownStep("close EB tx sidecar", () -> ebTxStoreClosed.set(true)),
                new ShutdownStep("close chain db", () -> chainDbClosed.set(true))));
    assertEquals(1, failed, "the throwing step is counted, not propagated");
    assertTrue(rawUtxoClosed.get(), "rawUtxo.close() must still run");
    assertTrue(ebTxStoreClosed.get(), "ebTxStore.close() must still run (#193 sidecar flush)");
    assertTrue(chainDbClosed.get(), "chainDb.close() must still run (clean ImmutableDb close)");
  }

  @Test
  void everyStepRunsEvenWhenSeveralFail() {
    // Isolation is per-step, not "until the first failure": a failing close must not hide the ones
    // after it either.
    AtomicBoolean last = new AtomicBoolean();
    int failed =
        FullNodeMain.runIsolatedShutdownSteps(
            List.of(
                new ShutdownStep(
                    "a",
                    () -> {
                      throw new IllegalStateException("a");
                    }),
                new ShutdownStep(
                    "b",
                    () -> {
                      throw new RuntimeException("b");
                    }),
                new ShutdownStep("c", () -> last.set(true))));
    assertEquals(2, failed);
    assertTrue(last.get(), "the last step still runs after two failures");
  }

  @Test
  void anErrorInOneStepStillClosesTheStores() {
    // This is the last code before the JVM exits: even an unexpected Error must not cost us the
    // remaining flushes/closes.
    AtomicBoolean chainDbClosed = new AtomicBoolean();
    int failed =
        FullNodeMain.runIsolatedShutdownSteps(
            List.of(
                new ShutdownStep(
                    "boom",
                    () -> {
                      throw new StackOverflowError("deep");
                    }),
                new ShutdownStep("close chain db", () -> chainDbClosed.set(true))));
    assertEquals(1, failed);
    assertTrue(chainDbClosed.get());
  }

  @Test
  void aCleanShutdownRunsEveryStepInOrderAndReportsNoFailures() {
    // (+) the positive case: order is preserved (the stores close AFTER the final checkpoints) and
    // a clean shutdown reports zero failures.
    StringBuilder order = new StringBuilder();
    int failed =
        FullNodeMain.runIsolatedShutdownSteps(
            List.of(
                new ShutdownStep("stop mithril signer", () -> order.append('1')),
                new ShutdownStep("final UTxO-overlay checkpoint", () -> order.append('2')),
                new ShutdownStep("final settled ledger checkpoint", () -> order.append('3')),
                new ShutdownStep("close chain db", () -> order.append('4'))));
    assertEquals(0, failed);
    assertEquals("1234", order.toString(), "steps run in the listed order");
  }

  @Test
  void aNoOpStepListIsHarmless() {
    assertEquals(0, FullNodeMain.runIsolatedShutdownSteps(List.of()));
    AtomicBoolean ran = new AtomicBoolean();
    assertEquals(
        0,
        FullNodeMain.runIsolatedShutdownSteps(
            List.of(new ShutdownStep("absent resource", () -> ran.set(true)))));
    assertTrue(ran.get());
    assertFalse(Thread.currentThread().isInterrupted(), "the runner leaves no thread state behind");
  }
}
