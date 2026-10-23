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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.network.protocols.leios.FreshestFirstFetchPolicy.Offer;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * NET-2: {@code LeiosFollow.OfferQueue} stored announced endorsement-block offers in an unbounded
 * {@code HashMap} fed at wire speed by the announce/notify streams while the fetch worker drains
 * one EB per round-trip — a single hostile Leios upstream announcing distinct EB hashes faster than
 * fetch RTT grew it without bound. The queue is now capped at {@link
 * LeiosFollow.OfferQueue#MAX_OFFERS} distinct offers (drop-newest past the cap, counted).
 */
final class Regression_net2_offerqueue_bounded {

  private static byte[] hash(int n) {
    byte[] h = new byte[32];
    h[0] = (byte) (n >>> 24);
    h[1] = (byte) (n >>> 16);
    h[2] = (byte) (n >>> 8);
    h[3] = (byte) n;
    return h;
  }

  @Test
  @Timeout(30)
  @DisplayName("NET-2: distinct offers past the cap are dropped and counted, never queued")
  void floodOfDistinctOffersIsCapped() {
    AtomicBoolean running = new AtomicBoolean(true);
    LeiosFollow.OfferQueue queue = new LeiosFollow.OfferQueue(running::get);

    int over = 50;
    for (int i = 0; i < LeiosFollow.OfferQueue.MAX_OFFERS + over; i++) {
      queue.add(new Offer(i, hash(i), 100));
    }

    assertEquals(
        LeiosFollow.OfferQueue.MAX_OFFERS,
        queue.queuedOfferCount(),
        "the queue must never hold more than MAX_OFFERS distinct offers");
    assertEquals(over, queue.droppedOfferCount(), "every past-cap offer is dropped and counted");

    // The kept set is the first MAX_OFFERS (drop-newest): the flood displaces nothing.
    running.set(false);
    int drained = 0;
    long maxSlot = Long.MIN_VALUE;
    Offer taken;
    while ((taken = queue.takeFreshest()) != null) {
      drained++;
      maxSlot = Math.max(maxSlot, taken.slot());
    }
    assertEquals(LeiosFollow.OfferQueue.MAX_OFFERS, drained, "exactly the capped set drains");
    assertEquals(
        LeiosFollow.OfferQueue.MAX_OFFERS - 1, maxSlot, "freshest-first still serves the kept set");
  }

  @Test
  @Timeout(30)
  @DisplayName("NET-2: re-announcing a queued EB still merges (no drop counted)")
  void duplicateAnnounceStillMergesBelowCap() {
    AtomicBoolean running = new AtomicBoolean(true);
    LeiosFollow.OfferQueue queue = new LeiosFollow.OfferQueue(running::get);

    queue.add(new Offer(5, hash(1), 100));
    queue.add(new Offer(5, hash(1), 900)); // same EB, known (larger) size wins
    assertEquals(1, queue.queuedOfferCount());
    assertEquals(0, queue.droppedOfferCount(), "a merge is not a drop");

    Offer taken = queue.takeFreshest();
    assertNotNull(taken);
    assertEquals(900, taken.ebSize(), "the larger known size wins the merge");
    running.set(false);
    assertNull(queue.takeFreshest(), "shutdown (running=false) ends the drain");
  }
}
