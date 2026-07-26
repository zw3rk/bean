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

import com.zw3rk.bean.observability.tip.TipEventV1;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@link TipEventSinkWiring} bridges the retained {@link TipEvents} bus (#137, the same signal the
 * producer's late-spin wakes on) to neutral, optional destinations.
 */
final class TipEventSinkWiringTest {

  private static final byte[] HASH =
      HexFormat.of().parseHex("cafe00000000000000000000000000000000000000000000000000000000babe");

  /** A sink that counts down a latch on every event it records — avoids a sleep-based poll. */
  private static final class LatchedSink {
    final List<TipEventV1> events = new CopyOnWriteArrayList<>();
    final CountDownLatch latch;

    LatchedSink(int expectedCalls) {
      this.latch = new CountDownLatch(expectedCalls);
    }

    void accept(TipEventV1 event) {
      events.add(event);
      latch.countDown();
    }
  }

  @Test
  @Timeout(5)
  void publishedTipReachesTheSinkWithTheAdoptedFields() throws InterruptedException {
    TipEvents tipEvents = new TipEvents();
    LatchedSink sink = new LatchedSink(1);
    AtomicBoolean running = new AtomicBoolean(true);

    TipEventSinkWiring.start(tipEvents, List.of(sink::accept), running::get);
    tipEvents.publish(new TipEvent(999L, 42L, HASH, 1_700_000_000_000L));

    assertTrue(sink.latch.await(3, TimeUnit.SECONDS), "the subscriber loop must dispatch");
    running.set(false); // let the background loop exit
    TipEventV1 event = sink.events.get(0);
    assertEquals(42, event.blockNo());
    assertEquals(999, event.slot());
    assertEquals(HexFormat.of().formatHex(HASH), HexFormat.of().formatHex(event.hash()));
    assertEquals(1_700_000_000_000L, event.adoptedAtMillis());
  }

  @Test
  @Timeout(5)
  void aPublishedTipFansOutToEveryConfiguredSink() throws InterruptedException {
    TipEvents tipEvents = new TipEvents();
    LatchedSink first = new LatchedSink(1);
    LatchedSink second = new LatchedSink(1);
    AtomicBoolean running = new AtomicBoolean(true);

    TipEventSinkWiring.start(tipEvents, List.of(first::accept, second::accept), running::get);
    tipEvents.publish(new TipEvent(1L, 1L, HASH, 0L));

    assertTrue(first.latch.await(3, TimeUnit.SECONDS), "first sink must receive the event");
    assertTrue(second.latch.await(3, TimeUnit.SECONDS), "second sink must receive the same event");
    running.set(false);
    assertEquals(1, first.events.size());
    assertEquals(1, second.events.size());
  }

  @Test
  @Timeout(5)
  void awaitTimeoutDoesNotRedispatchTheLatestAdoption() throws InterruptedException {
    TipEvents tipEvents = new TipEvents();
    LatchedSink sink = new LatchedSink(1);
    AtomicBoolean running = new AtomicBoolean(true);

    TipEventSinkWiring.start(tipEvents, List.of(sink::accept), running::get, 50L);
    tipEvents.publish(new TipEvent(1L, 1L, HASH, 0L));
    assertTrue(sink.latch.await(2, TimeUnit.SECONDS), "first adoption must be dispatched");

    Thread.sleep(180L); // several liveness timeouts without a newer generation
    assertEquals(1, sink.events.size(), "an unchanged generation must never be re-dispatched");
    running.set(false);
    tipEvents.publish(new TipEvent(2L, 2L, HASH, 0L)); // wake the subscriber so it can exit
  }

  @Test
  void noConfiguredSinksMeansNoSubscriberIsStarted() {
    // (−) an empty sink list (e.g. no provider artifact) must be a pure no-op: start()
    // returns immediately and never touches the bus.
    TipEvents tipEvents = new TipEvents();
    TipEventSinkWiring.start(tipEvents, List.of(), () -> true);
    // No sink was registered, so publishing must not throw / block on anything odd.
    tipEvents.publish(new TipEvent(1L, 1L, HASH, 0L));
  }
}
