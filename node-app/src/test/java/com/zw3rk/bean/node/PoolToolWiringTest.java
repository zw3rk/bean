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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.forge.ForgeAdoptionOracle.Request;
import com.zw3rk.bean.node.forge.ForgeAdoptionOracle.Response;
import com.zw3rk.bean.node.forge.ForgeAdoptionOracle.Transport;
import com.zw3rk.bean.node.pooltool.PoolToolReporter;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@link PoolToolWiring} — the bridge between the {@link TipEvents} bus (#137, the same signal the
 * producer's late-spin wakes on) and one or more {@link PoolToolReporter}s. {@link
 * PoolToolReporter} itself is unit-tested thread-free ({@code PoolToolReporterTest}); this covers
 * only the glue: does a published tip reach every configured reporter with the right fields.
 */
final class PoolToolWiringTest {

  private static final byte[] HASH =
      HexFormat.of().parseHex("cafe00000000000000000000000000000000000000000000000000000000babe");

  /** A transport that counts down a latch on every call it records — avoids a sleep-based poll. */
  private static final class LatchedTransport implements Transport {
    final List<Request> requests = new CopyOnWriteArrayList<>();
    final CountDownLatch latch;

    LatchedTransport(int expectedCalls) {
      this.latch = new CountDownLatch(expectedCalls);
    }

    @Override
    public Response send(Request request) {
      requests.add(request);
      latch.countDown();
      return new Response(200, "{\"success\":true}");
    }
  }

  @Test
  @Timeout(5)
  void publishedTipReachesTheReporterWithTheAdoptedFields() throws InterruptedException {
    TipEvents tipEvents = new TipEvents();
    LatchedTransport transport = new LatchedTransport(1);
    PoolToolReporter reporter =
        new PoolToolReporter(
            transport,
            PoolToolReporter.DEFAULT_URL,
            "key",
            "pool1hex",
            "",
            "bean",
            "v1",
            0,
            System::currentTimeMillis);
    AtomicBoolean running = new AtomicBoolean(true);

    PoolToolWiring.start(tipEvents, List.of(reporter), running::get);
    tipEvents.publish(new TipEvent(999L, 42L, HASH, 1_700_000_000_000L));

    assertTrue(transport.latch.await(3, TimeUnit.SECONDS), "the subscriber loop must post");
    running.set(false); // let the background loop exit
    String body = transport.requests.get(0).body();
    assertTrue(body.contains("\"blockNo\":42"), body);
    assertTrue(body.contains("\"slotNo\":999"), body);
    assertTrue(body.contains("\"blockHash\":\"" + HexFormat.of().formatHex(HASH) + "\""), body);
  }

  @Test
  @Timeout(5)
  void aPublishedTipFansOutToEveryConfiguredPoolReporter() throws InterruptedException {
    TipEvents tipEvents = new TipEvents();
    LatchedTransport t1 = new LatchedTransport(1);
    LatchedTransport t2 = new LatchedTransport(1);
    PoolToolReporter r1 =
        new PoolToolReporter(
            t1, PoolToolReporter.DEFAULT_URL, "key", "poolA", "", "bean", "v1", 0,
            System::currentTimeMillis);
    PoolToolReporter r2 =
        new PoolToolReporter(
            t2, PoolToolReporter.DEFAULT_URL, "key", "poolB", "", "bean", "v1", 0,
            System::currentTimeMillis);
    AtomicBoolean running = new AtomicBoolean(true);

    PoolToolWiring.start(tipEvents, List.of(r1, r2), running::get);
    tipEvents.publish(new TipEvent(1L, 1L, HASH, 0L));

    assertTrue(t1.latch.await(3, TimeUnit.SECONDS), "pool A must be reported to");
    assertTrue(t2.latch.await(3, TimeUnit.SECONDS), "pool B must be reported to — same tip");
    running.set(false);
    assertEquals(1, t1.requests.size());
    assertEquals(1, t2.requests.size());
  }

  @Test
  void noConfiguredReportersMeansNoSubscriberIsStarted() {
    // (−) an empty reporter list (e.g. --pooltool-api-key absent) must be a pure no-op: start()
    // returns immediately and never touches the bus.
    TipEvents tipEvents = new TipEvents();
    PoolToolWiring.start(tipEvents, List.of(), () -> true);
    // No reporter was registered, so publishing must not throw / block on anything odd.
    tipEvents.publish(new TipEvent(1L, 1L, HASH, 0L));
  }
}
