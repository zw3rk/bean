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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Mempool;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/** The pending-parent seam: fire-and-forget, process-wide, lazy decode. */
final class PendingParentFeedTest {

  private static PendingParent parent(Supplier<List<Mempool.Tx>> txs) {
    return new PendingParent(new byte[32], new byte[32], 9, 1, 0, false, false, txs);
  }

  @Test
  void theFeedIsOneProcessWideInstance() {
    assertSame(PendingParentFeed.shared(), PendingParentFeed.shared());
  }

  @Test
  void aThrowingSubscriberNeverReachesTheFetchPath_andTheOthersStillSeeTheOffer() {
    PendingParentFeed feed = new PendingParentFeed();
    AtomicInteger seen = new AtomicInteger();
    feed.subscribe(
        p -> {
          throw new IllegalStateException("consumer bug");
        });
    feed.subscribe(p -> seen.incrementAndGet());
    feed.subscribe(p -> seen.incrementAndGet());
    PendingParent p = parent(() -> List.of());
    feed.offer(p); // does not throw
    assertEquals(2, seen.get());
    assertSame(p, feed.latest());
  }

  @Test
  void offeringDoesNotDecodeTheBody_theWorkerDoes() {
    PendingParentFeed feed = new PendingParentFeed();
    AtomicInteger decodes = new AtomicInteger();
    feed.subscribe(p -> {});
    PendingParent p =
        parent(
            () -> {
              decodes.incrementAndGet();
              return List.of();
            });
    feed.offer(p);
    assertEquals(0, decodes.get(), "the follow thread decodes nothing");
    p.txs();
    assertEquals(1, decodes.get());
  }

  @Test
  void subscribersComeAndGo_andNobodyListeningMeansTheFollowPathDoesNoWork() {
    PendingParentFeed feed = new PendingParentFeed();
    assertFalse(feed.hasSubscribers());
    java.util.function.Consumer<PendingParent> c = p -> {};
    feed.subscribe(c);
    assertTrue(feed.hasSubscribers());
    feed.unsubscribe(c);
    assertFalse(feed.hasSubscribers());
    feed.clear();
    assertNull(feed.latest());
  }

  @Test
  void ownIssuersAndTheEpochMapAreSetByTheWiring() {
    PendingParentFeed feed = new PendingParentFeed();
    byte[] ours = new byte[28];
    ours[0] = 5;
    assertFalse(feed.isOwnIssuer(ours));
    feed.registerOwnIssuer(ours);
    assertTrue(feed.isOwnIssuer(ours));
    assertEquals(-1L, feed.epochOf(10), "unknown until wired");
    feed.setEpochOf(slot -> slot / 100);
    assertEquals(3L, feed.epochOf(350));
  }
}
