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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.mithril.MithrilEntityFlags.Mode;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The ordered shutdown hook sizes {@link MithrilSignerLoop#SHUTDOWN_JOIN_TIMEOUT} as ONE bound. The
 * loop thread and the entity worker share that deadline: with both stuck uninterruptibly the stop
 * returns after about one timeout, not one per thread.
 */
final class MithrilSignerLoopShutdownDeadlineTest {

  @TempDir Path dir;

  private static void awaitUninterruptibly(CountDownLatch release) {
    while (release.getCount() > 0) {
      try {
        release.await();
      } catch (InterruptedException ignored) {
        // deliberately stuck: models a store read that does not honour the interrupt
      }
    }
  }

  @Test
  void aStuckLoopThreadAndAStuckWorkerShareOneShutdownDeadline() throws Exception {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    CountDownLatch release = new CountDownLatch(1);
    CountDownLatch workerStuck = new CountDownLatch(1);
    var ctx = h.ctx(14_022_599);
    ctx.beacon =
        () -> {
          workerStuck.countDown();
          awaitUninterruptibly(release);
          return Optional.empty();
        };
    var parts = h.runtime(new MithrilEntityFlags(Mode.SIGN, Mode.OFF, Mode.OFF, Mode.SIGN));
    MithrilEntityRuntime runtime =
        h.runtime(
            new MithrilEntityFlags(Mode.SIGN, Mode.OFF, Mode.OFF, Mode.SIGN),
            parts.ledger(),
            parts.policy(),
            false);
    MithrilChainObserver base = new EntityRuntimeHarness.FixedObserver();
    CountDownLatch tickStuck = new CountDownLatch(1);
    MithrilChainObserver stuckObserver =
        new MithrilChainObserver() {
          @Override
          public long currentEpoch() {
            tickStuck.countDown();
            awaitUninterruptibly(release);
            return base.currentEpoch();
          }

          @Override
          public MithrilBeacon beacon() {
            return base.beacon();
          }

          @Override
          public Era currentEra() {
            return base.currentEra();
          }

          @Override
          public Optional<Tip> tip() {
            return base.tip();
          }

          @Override
          public Map<String, Long> stakeDistribution(long epoch) {
            return base.stakeDistribution(epoch);
          }
        };
    MithrilSignerLoop loop =
        new MithrilSignerLoop(
            stuckObserver,
            h.aggregator,
            h.custody,
            h.context(),
            new MithrilSignerLoop.Config(Duration.ofSeconds(30), true),
            null,
            runtime);
    try {
      loop.start();
      runtime.kick();
      assertTrue(tickStuck.await(10, TimeUnit.SECONDS), "the loop tick is stuck");
      assertTrue(workerStuck.await(10, TimeUnit.SECONDS), "the entity worker is stuck");

      long t0 = System.nanoTime();
      boolean exited = loop.stopAndJoin(Duration.ofMillis(1500));
      long ms = Duration.ofNanos(System.nanoTime() - t0).toMillis();

      assertFalse(exited, "both threads are still stuck");
      assertTrue(
          ms < 2400, "one shared deadline (1500 ms), not one per thread: took " + ms + " ms");
    } finally {
      release.countDown();
      loop.stopAndJoin(Duration.ofSeconds(5));
    }
  }
}
