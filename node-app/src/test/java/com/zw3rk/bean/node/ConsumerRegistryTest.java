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

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * The inbound-chain-consumer registry ({@link ConsumerRegistry}) — keyed by connection/session id,
 * never by source IP (all our inbound peers arrive over a reverse-SSH tunnel as {@code 127.0.0.1}).
 */
final class ConsumerRegistryTest {

  /** A registry on a mutable clock so timestamps and intervals are deterministic. */
  private static final class Fixture {
    final AtomicReference<Instant> now = new AtomicReference<>(Instant.EPOCH);
    final ConsumerRegistry registry = new ConsumerRegistry(now::get);

    void at(long epochMillis) {
      now.set(Instant.ofEpochMilli(epochMillis));
    }
  }

  @Test
  void registerThenUnregisterTracksMembership() {
    Fixture f = new Fixture();
    f.at(1_000);
    f.registry.register("inbound:/127.0.0.1:55001");
    assertEquals(1, f.registry.snapshot().size());
    assertEquals(
        Instant.ofEpochMilli(1_000), f.registry.snapshot().get(0).connectedAt());

    f.registry.unregister("inbound:/127.0.0.1:55001");
    assertTrue(f.registry.snapshot().isEmpty());
  }

  @Test
  void distinctConnectionsFromTheSameIpAreSeparateConsumers() {
    // The whole point: two reverse-SSH-tunnelled peers BOTH look like 127.0.0.1; only the ephemeral
    // port (i.e. the connection/session id) distinguishes them. Keying by id keeps them distinct.
    Fixture f = new Fixture();
    f.registry.register("inbound:/127.0.0.1:55001");
    f.registry.register("inbound:/127.0.0.1:55002");
    assertEquals(2, f.registry.snapshot().size());
  }

  @Test
  void markRequestNextRecordsCadenceAndInterval() {
    Fixture f = new Fixture();
    f.at(10_000);
    f.registry.register("c1");
    f.at(10_500);
    f.registry.markRequestNext("c1"); // first RequestNext — no prior, so no interval yet
    f.at(11_300);
    f.registry.markRequestNext("c1"); // +800ms

    ConsumerRegistry.ConsumerSnapshot s = f.registry.snapshot().get(0);
    assertEquals(2, s.requestNextCount());
    assertEquals(Instant.ofEpochMilli(11_300), s.lastRequestNextAt().orElseThrow());
    assertEquals(800, s.lastRequestNextIntervalMillis().orElseThrow());
  }

  @Test
  void parkedAtTipCountReflectsParkedConsumersOnly() {
    Fixture f = new Fixture();
    f.registry.register("a");
    f.registry.register("b");
    f.registry.register("c");
    f.registry.setParked("a", true);
    f.registry.setParked("b", true);
    // c stays unparked (still catching up)
    assertEquals(2, f.registry.parkedAtTipCount());

    f.registry.setParked("a", false); // woke / served
    assertEquals(1, f.registry.parkedAtTipCount());
    assertTrue(f.registry.snapshot().stream().anyMatch(s -> s.parked() && s.id().equals("b")));
    assertFalse(f.registry.snapshot().stream().anyMatch(s -> s.parked() && s.id().equals("a")));
  }

  @Test
  void recordServedAccumulatesBlocksAndLatestSlot() {
    Fixture f = new Fixture();
    f.registry.register("c1");
    f.registry.recordServed("c1", 100L, 3);
    f.registry.recordServed("c1", 137L, 1);

    ConsumerRegistry.ConsumerSnapshot s = f.registry.snapshot().get(0);
    assertEquals(4, s.blocksServed());
    assertEquals(137L, s.lastServedSlot().orElseThrow());
  }

  @Test
  void unknownIdUpdatesAreNoOpsNotErrors() {
    // Updates can race a disconnect (unregister), so an update for an absent id must be ignored, not
    // throw, and must not resurrect the consumer.
    Fixture f = new Fixture();
    f.registry.markRequestNext("ghost");
    f.registry.setParked("ghost", true);
    f.registry.recordServed("ghost", 1L, 1);
    assertTrue(f.registry.snapshot().isEmpty());
    assertEquals(0, f.registry.parkedAtTipCount());
  }

  @Test
  void concurrentUpdatesAcrossManyConnectionsAreConsistent() throws InterruptedException {
    Fixture f = new Fixture();
    int connections = 64;
    int requestsEach = 500;
    for (int i = 0; i < connections; i++) {
      f.registry.register("c" + i);
    }
    CountDownLatch start = new CountDownLatch(1);
    CountDownLatch done = new CountDownLatch(connections);
    for (int i = 0; i < connections; i++) {
      final String id = "c" + i;
      Thread.ofVirtual()
          .start(
              () -> {
                try {
                  start.await();
                  for (int r = 0; r < requestsEach; r++) {
                    f.registry.markRequestNext(id);
                    f.registry.recordServed(id, r, 1);
                    f.registry.setParked(id, (r & 1) == 0);
                  }
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                } finally {
                  done.countDown();
                }
              });
    }
    start.countDown();
    assertTrue(done.await(30, java.util.concurrent.TimeUnit.SECONDS));

    List<ConsumerRegistry.ConsumerSnapshot> snap = f.registry.snapshot();
    assertEquals(connections, snap.size());
    for (ConsumerRegistry.ConsumerSnapshot s : snap) {
      assertEquals(requestsEach, s.requestNextCount());
      assertEquals(requestsEach, s.blocksServed());
    }
  }

  @Test
  void announceToPullLatencyPerConsumer() {
    // Step 5 (#48): correlate, per consumer, the time from when we announce a header (RollForward)
    // to when that same consumer pulls the block (BlockFetch) — a per-peer "how slow is it to
    // fetch what we offered". Matched by slot; the latest such latency is exposed.
    Fixture f = new Fixture();
    f.registry.register("c1");
    f.at(1_000);
    f.registry.markAnnounced("c1", 500L); // we rolled slot 500's header to c1
    f.at(1_120);
    f.registry.recordServed("c1", 500L, 1); // c1 pulled slot 500 → 120ms after the announce

    ConsumerRegistry.ConsumerSnapshot s = f.registry.snapshot().get(0);
    assertEquals(120, s.lastAnnounceToPullMillis().orElseThrow());
  }

  @Test
  void announceToPullLatencyAbsentUntilAMatchingPull() {
    Fixture f = new Fixture();
    f.registry.register("c1");
    f.at(0);
    f.registry.markAnnounced("c1", 500L);
    f.at(50);
    f.registry.recordServed("c1", 999L, 1); // a pull for a DIFFERENT slot — not a match
    assertTrue(f.registry.snapshot().get(0).lastAnnounceToPullMillis().isEmpty());
  }

  @Test
  void medianRequestNextIntervalAcrossConsumers() {
    // The periodic summary needs a single cadence figure; the registry exposes the median of each
    // consumer's most-recent RequestNext interval (consumers without an interval yet are excluded).
    Fixture f = new Fixture();
    f.at(0);
    f.registry.register("a");
    f.registry.register("b");
    f.registry.register("c"); // c never sends a 2nd RequestNext ⇒ no interval ⇒ excluded
    f.at(0);
    f.registry.markRequestNext("a");
    f.registry.markRequestNext("b");
    f.registry.markRequestNext("c");
    f.at(200);
    f.registry.markRequestNext("a"); // a interval = 200ms
    f.at(600);
    f.registry.markRequestNext("b"); // b interval = 600ms

    assertEquals(Duration.ofMillis(400), f.registry.medianRequestNextInterval().orElseThrow());
  }
}
