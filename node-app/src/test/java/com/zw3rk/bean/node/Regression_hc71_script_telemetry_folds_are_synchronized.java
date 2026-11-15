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

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/**
 * HC71 — {@code recordScriptIntegrity}/{@code recordScriptPlan} were plain {@code +=} and list
 * appends while the sibling {@code recordMonitored} is synchronized for the follow thread, the
 * settled catch-up and the gate's monitor worker. Concurrent folds must lose no counts.
 */
final class Regression_hc71_script_telemetry_folds_are_synchronized {

  private static final int THREADS = 8;
  private static final int PER_THREAD = 200_000;

  @Test
  void concurrentFoldsLoseNoCounts() throws Exception {
    BlockValidator validator = new BlockValidator(null, null, -1);
    CountDownLatch go = new CountDownLatch(1);
    List<Thread> threads =
        IntStream.range(0, THREADS)
            .mapToObj(
                t ->
                    new Thread(
                        () -> {
                          try {
                            go.await();
                          } catch (InterruptedException e) {
                            return;
                          }
                          for (int i = 0; i < PER_THREAD; i++) {
                            validator.recordScriptIntegrity(1, 1, List.of("d"));
                            validator.recordScriptPlan(1, 1, List.of("d"));
                          }
                        }))
            .toList();
    threads.forEach(Thread::start);
    go.countDown();
    for (Thread t : threads) {
      t.join();
    }
    long expected = (long) THREADS * PER_THREAD;
    assertEquals(expected, validator.scriptIntegrityJudged());
    assertEquals(expected, validator.scriptIntegrityDivergenceCount());
    assertEquals(expected, validator.scriptPlanJudged());
    assertEquals(expected, validator.scriptPlanDivergenceCount());
    assertEquals(
        BlockValidator.DIVERGENCE_DETAIL_CAP, validator.scriptIntegrityDivergenceDetails().size());
  }
}
