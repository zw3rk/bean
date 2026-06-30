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
package com.zw3rk.bean.index.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.OutputRef;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The chain-event ingestor: roll-forward / roll-back / roll-back-to-origin (ADR-0011; rules 4/8). */
final class IndexIngestorTest {

  @Test
  void appliesRollForwardThenRollsBack() {
    InMemoryIndex idx = new InMemoryIndex();
    IndexIngestor ingestor = new IndexIngestor(idx);
    byte[] addrA = Fixtures.baseAddress(0x01, 0x02);

    ingestor.ingest(
        new ChainEvent.RollForward(
            new IngestBlock(
                Fixtures.point(100, 0xA1),
                1,
                List.of(Fixtures.btx(Fixtures.tx(0x10, List.of(), List.of(Fixtures.adaOut(addrA, 1_000_000L))))))));
    OutputRef refA = new OutputRef(Fixtures.txId(0x10), 0);
    ingestor.ingest(
        new ChainEvent.RollForward(
            new IngestBlock(
                Fixtures.point(200, 0xB2),
                2,
                List.of(Fixtures.btx(Fixtures.tx(0x20, List.of(Fixtures.input(0x10, 0)), List.of(Fixtures.adaOut(addrA, 900_000L))))))));
    assertFalse(idx.getMatch(refA).orElseThrow().isUnspent());

    ingestor.ingest(new ChainEvent.RollBackward(Fixtures.point(100, 0xA1)));
    assertEquals(new IndexPoint(100, Fixtures.hash32(0xA1)), idx.tip().orElseThrow());
    assertTrue(idx.getMatch(refA).orElseThrow().isUnspent(), "spend reversed by rollback");

    ingestor.ingest(new ChainEvent.RollBackwardToOrigin());
    assertTrue(idx.tip().isEmpty());
    assertEquals(0, idx.matchCount());
  }

  @Test
  @Timeout(10)
  void stopAndDrainWaitsForPublishAndRejectsLaterEvents() throws Exception {
    InMemoryIndex idx = new InMemoryIndex();
    ChainEventBus bus = new ChainEventBus();
    CountDownLatch publishEntered = new CountDownLatch(1);
    CountDownLatch releasePublish = new CountDownLatch(1);
    CountDownLatch stopReturned = new CountDownLatch(1);
    AtomicInteger publishes = new AtomicInteger();
    bus.subscribe(
        event -> {
          publishes.incrementAndGet();
          publishEntered.countDown();
          try {
            releasePublish.await(5, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });
    IndexIngestor ingestor = new IndexIngestor(idx, bus);

    Thread ingesting =
        Thread.ofVirtual()
            .start(() -> ingestor.ingest(new ChainEvent.RollForward(emptyBlock(100, 0xA1, 1))));
    assertTrue(publishEntered.await(1, TimeUnit.SECONDS), "publish is in flight");

    Thread stopping =
        Thread.ofVirtual()
            .start(
                () -> {
                  ingestor.stopAndDrain();
                  stopReturned.countDown();
                });
    assertFalse(stopReturned.await(100, TimeUnit.MILLISECONDS), "stop waits for publish");

    releasePublish.countDown();
    ingesting.join();
    stopping.join();

    assertTrue(stopReturned.await(1, TimeUnit.SECONDS), "stop returned after publish drained");
    assertEquals(new IndexPoint(100, Fixtures.hash32(0xA1)), idx.tip().orElseThrow());

    ingestor.ingest(new ChainEvent.RollForward(emptyBlock(200, 0xB2, 2)));
    assertEquals(
        new IndexPoint(100, Fixtures.hash32(0xA1)),
        idx.tip().orElseThrow(),
        "events after stop are ignored");
    assertEquals(1, publishes.get(), "ignored events are not published to projections");
  }

  private static IngestBlock emptyBlock(long slot, int hashFill, long blockNo) {
    return new IngestBlock(Fixtures.point(slot, hashFill), blockNo, List.of());
  }
}
