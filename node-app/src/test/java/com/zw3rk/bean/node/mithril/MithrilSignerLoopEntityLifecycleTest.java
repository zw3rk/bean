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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.MithrilEntityFlags.Mode;
import com.zw3rk.bean.node.perf.MetricsSections;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * S2e: {@code stopAndJoin} stops the entity runtime even when no loop thread was ever started
 * (before, the runtime's worker and its process-wide metrics section outlived the loop), and the
 * entity worker is kicked before the aggregator is asked for anything, so an aggregator outage does
 * not stall store upkeep.
 */
final class MithrilSignerLoopEntityLifecycleTest {

  @TempDir Path dir;

  private MithrilSignerLoop loop(EntityRuntimeHarness h, MithrilEntityRuntime runtime) {
    return new MithrilSignerLoop(
        new EntityRuntimeHarness.FixedObserver(),
        h.aggregator,
        h.custody,
        h.context(),
        new MithrilSignerLoop.Config(Duration.ofSeconds(30), true),
        null,
        runtime);
  }

  @Test
  void stopAndJoinStopsTheEntityRuntimeWhenNoLoopThreadRuns() {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.ctx(14_022_599);
    var flags = new MithrilEntityFlags(Mode.SIGN, Mode.OFF, Mode.OFF, Mode.SIGN);
    var parts = h.runtime(flags);
    MithrilEntityRuntime runtime = h.runtime(flags, parts.ledger(), parts.policy(), false);
    MithrilSignerLoop loop = loop(h, runtime);
    runtime.start();
    assertTrue(MetricsSections.shared().render().contains("bean_mithril_"));

    assertTrue(loop.stopAndJoin(Duration.ofSeconds(5)));

    assertFalse(
        MetricsSections.shared().render().contains("bean_mithril_"),
        "the runtime's metrics section is gone: its worker stopped");
  }

  @Test
  void anUnreachableAggregatorStillKicksTheEntityWorker() {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.ctx(14_022_599);
    var flags = new MithrilEntityFlags(Mode.SIGN, Mode.OFF, Mode.OFF, Mode.SIGN);
    var parts = h.runtime(flags);
    MithrilEntityRuntime runtime = h.runtime(flags, parts.ledger(), parts.policy(), true);
    SignerAggregatorClient down =
        (SignerAggregatorClient)
            Proxy.newProxyInstance(
                SignerAggregatorClient.class.getClassLoader(),
                new Class<?>[] {SignerAggregatorClient.class},
                (proxy, method, args) -> {
                  if (method.getName().equals("epochSettings")) {
                    throw new IOException("aggregator unreachable");
                  }
                  throw new UnsupportedOperationException(method.getName());
                });
    MithrilSignerLoop loop =
        new MithrilSignerLoop(
            new EntityRuntimeHarness.FixedObserver(),
            down,
            h.custody,
            h.context(),
            new MithrilSignerLoop.Config(Duration.ofSeconds(30), true),
            null,
            runtime);

    assertEquals(MithrilSignerLoop.TickOutcome.ERROR, loop.tick());

    assertTrue(
        runtime.counters().getOrDefault("runs_full", 0L) >= 1,
        "store upkeep runs although /epoch-settings failed");
  }
}
