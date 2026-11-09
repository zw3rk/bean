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

import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * ZD164: a shutdown that lands before the Mithril signer's stop is bound used to find an empty
 * ref and skip the stop. {@link LateBoundStop} stops the loop whichever of shutdown and start
 * comes second, exactly once.
 */
final class Regression_zd164_shutdown_before_the_signer_binds_still_stops_it {

  @Test
  void aShutdownBeforeTheLoopExistsStopsItTheMomentItIsBound() {
    LateBoundStop late = new LateBoundStop();
    AtomicInteger stops = new AtomicInteger();
    late.stop().run(); // the shutdown hook fires inside the start window
    assertEquals(0, stops.get(), "nothing to stop yet");
    late.bind(stops::incrementAndGet); // the loop appears
    assertEquals(1, stops.get(), "the pending shutdown stops it immediately");
  }

  @Test
  void aShutdownAfterTheLoopIsBoundStopsItOnce() {
    LateBoundStop late = new LateBoundStop();
    AtomicInteger stops = new AtomicInteger();
    late.bind(stops::incrementAndGet);
    assertEquals(0, stops.get(), "binding alone does not stop the loop");
    late.stop().run();
    late.stop().run();
    assertEquals(1, stops.get(), "stopped exactly once");
  }

  @Test
  void noShutdownMeansNoStop() {
    LateBoundStop late = new LateBoundStop();
    AtomicInteger stops = new AtomicInteger();
    late.bind(stops::incrementAndGet);
    assertEquals(0, stops.get());
  }

  @Test
  void aShutdownWithNoSignerEverStartedIsANoOp() {
    new LateBoundStop().stop().run(); // must not throw
  }

  @Test
  void aShutdownBeforeTheStartSkipsTheStartSoNothingRunsUnderClosedStores() {
    LateBoundStop late = new LateBoundStop();
    AtomicInteger starts = new AtomicInteger();
    AtomicInteger stops = new AtomicInteger();
    late.stop().run(); // the hook fires before startAndBind
    boolean ran =
        late.startAndBind(
            () -> {
              starts.incrementAndGet();
              return Optional.of(stops::incrementAndGet);
            });
    assertFalse(ran, "start skipped");
    assertEquals(0, starts.get(), "the loop was never created");
    assertEquals(0, stops.get());
  }

  @Test
  void aShutdownDuringTheStartWaitsForTheBindThenStopsTheNewLoop() throws Exception {
    LateBoundStop late = new LateBoundStop();
    AtomicInteger stops = new AtomicInteger();
    CountDownLatch inStart = new CountDownLatch(1);
    CountDownLatch finishStart = new CountDownLatch(1);
    Thread starter =
        new Thread(
            () ->
                late.startAndBind(
                    () -> {
                      inStart.countDown();
                      try {
                        finishStart.await();
                      } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                      }
                      return Optional.of(stops::incrementAndGet);
                    }));
    starter.start();
    assertTrue(inStart.await(10, TimeUnit.SECONDS));
    Thread hook = new Thread(late.stop());
    hook.start();
    // The hook must be blocked on the monitor while the start is in progress.
    hook.join(300);
    assertTrue(hook.isAlive(), "stop waits for the in-progress start");
    assertEquals(0, stops.get());
    finishStart.countDown();
    hook.join(10_000);
    starter.join(10_000);
    assertFalse(hook.isAlive());
    assertEquals(1, stops.get(), "the new loop is stopped once it is bound");
  }

  @Test
  void aStartWithNoShutdownBindsAndALaterShutdownStopsIt() {
    LateBoundStop late = new LateBoundStop();
    AtomicInteger stops = new AtomicInteger();
    assertTrue(late.startAndBind(() -> Optional.of(stops::incrementAndGet)));
    late.stop().run();
    assertEquals(1, stops.get());
  }
}
