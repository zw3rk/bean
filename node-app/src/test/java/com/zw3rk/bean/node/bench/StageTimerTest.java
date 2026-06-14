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
package com.zw3rk.bean.node.bench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.bench.StageTimer.Stage;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Spec for {@link StageTimer}: NOOP records nothing; the recorder accumulates per stage. */
class StageTimerTest {

  @Test
  void noopRecordsNothingAndStillRunsTheBody() {
    AtomicInteger ran = new AtomicInteger();
    StageTimer.NOOP.time(Stage.APPLY, ran::incrementAndGet);
    assertEquals(1, ran.get()); // body ran; nowhere to assert "recorded nothing" beyond no throw
  }

  @Test
  void recorderAccumulatesPerStage() {
    RecordingStageTimer t = new RecordingStageTimer();
    t.record(Stage.DECODE, 100);
    t.record(Stage.DECODE, 50);
    t.record(Stage.APPLY, 7);
    assertEquals(150, t.totalNanos(Stage.DECODE));
    assertEquals(2, t.count(Stage.DECODE));
    assertEquals(7, t.totalNanos(Stage.APPLY));
    assertEquals(1, t.count(Stage.APPLY));
    assertEquals(0, t.totalNanos(Stage.WITNESS_VERIFY));
  }

  @Test
  void timeAttributesToTheRightStageAndReturnsValue() {
    RecordingStageTimer t = new RecordingStageTimer();
    String r = t.time(Stage.WITNESS_VERIFY, () -> "v");
    assertEquals("v", r);
    assertEquals(1, t.count(Stage.WITNESS_VERIFY));
    assertTrue(t.totalNanos(Stage.WITNESS_VERIFY) >= 0);
    assertEquals(0, t.count(Stage.DECODE));
  }

  @Test
  void resetClearsAccumulators() {
    RecordingStageTimer t = new RecordingStageTimer();
    t.record(Stage.PERSIST, 999);
    t.reset();
    assertEquals(0, t.totalNanos(Stage.PERSIST));
    assertEquals(0, t.count(Stage.PERSIST));
  }

  @Test
  void recorderIsThreadSafe() throws InterruptedException {
    RecordingStageTimer t = new RecordingStageTimer();
    int threads = 8;
    int perThread = 10_000;
    var pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
    try {
      var latch = new java.util.concurrent.CountDownLatch(threads);
      for (int i = 0; i < threads; i++) {
        pool.submit(
            () -> {
              for (int j = 0; j < perThread; j++) {
                t.record(Stage.WITNESS_VERIFY, 1);
              }
              latch.countDown();
            });
      }
      latch.await();
    } finally {
      pool.shutdown();
    }
    assertEquals((long) threads * perThread, t.totalNanos(Stage.WITNESS_VERIFY));
    assertEquals((long) threads * perThread, t.count(Stage.WITNESS_VERIFY));
  }
}
