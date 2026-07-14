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
package com.zw3rk.bean.index.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Loopback for {@link DemoLeiosIndexFollower}: drive a {@link LeiosRelayStore} in-process (the same
 * pub/sub a demo-wire network follower feeds) and assert the follower maps each notified EB/vote
 * into the {@link LeiosIndex}. Covers the subscribe-before-drain seeding path (an EB stored
 * <em>before</em> the follower subscribes must still be indexed) and the live path (EB + vote after
 * subscription).
 */
final class DemoLeiosIndexFollowerTest {

  private static byte[] hash32(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed * 11 + i);
    }
    return b;
  }

  private static void awaitTrue(BooleanSupplier condition, long timeoutMillis)
      throws InterruptedException {
    long deadlineNanos = System.nanoTime() + timeoutMillis * 1_000_000L;
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadlineNanos) {
        throw new AssertionError("condition not met within " + timeoutMillis + "ms");
      }
      Thread.sleep(5);
    }
  }

  @Test
  @Timeout(10)
  void indexesStoredEbsAndVotesFromTheRelayStore() throws InterruptedException {
    LeiosRelayStore store = new LeiosRelayStore();
    InMemoryLeiosIndex index = new InMemoryLeiosIndex();

    // (B.1) An EB observed BEFORE the follower subscribes — the seeded subscription must still
    // index
    // it, so nothing followed before start is dropped.
    DemoLeiosFetch.Block seededEb =
        new DemoLeiosFetch.Block(
            List.of(
                new DemoLeiosFetch.TxRef(hash32(1), 100),
                new DemoLeiosFetch.TxRef(hash32(2), 200)));
    DemoPoint seededPoint = new DemoPoint(100L, seededEb.computeEbHash());
    store.putEb(seededPoint, seededEb);

    try (DemoLeiosIndexFollower follower = new DemoLeiosIndexFollower(store, index)) {
      follower.start();

      // The live path: an EB and a committee vote observed AFTER subscription.
      DemoLeiosFetch.Block liveEb =
          new DemoLeiosFetch.Block(List.of(new DemoLeiosFetch.TxRef(hash32(3), 300)));
      DemoPoint livePoint = new DemoPoint(200L, liveEb.computeEbHash());
      store.putEb(livePoint, liveEb);
      store.putVotes(
          List.of(new DemoLeiosNotify.Vote(livePoint.ebHash(), 5, new byte[] {1, 2})));

      awaitTrue(
          () ->
              index.ebByHash(seededPoint.ebHash()).isPresent()
                  && index.ebByHash(livePoint.ebHash()).isPresent()
                  && !index.votesByEb(livePoint.ebHash()).isEmpty(),
          5_000);

      // Seeded EB indexed with its two references.
      LeiosEb seeded = index.ebByHash(seededPoint.ebHash()).orElseThrow();
      assertEquals(100L, seeded.slot());
      assertEquals(2, seeded.txRefCount());
      assertEquals(300L, seeded.totalTxBytes());
      assertEquals(2, index.ebTxRefs(seededPoint.ebHash()).orElseThrow().size());

      // Live EB indexed with its single reference.
      LeiosEb live = index.ebByHash(livePoint.ebHash()).orElseThrow();
      assertEquals(200L, live.slot());
      assertEquals(1, live.txRefCount());
      assertEquals(300L, live.totalTxBytes());

      // Live vote indexed, keyed to the live EB with the derived voter key.
      List<LeiosVote> votes = index.votesByEb(livePoint.ebHash());
      assertEquals(1, votes.size());
      assertEquals(0L, votes.get(0).slot()); // respin: the wire vote carries no slot
      assertArrayEquals(LeiosWireAdapter.voterKey(5), votes.get(0).voter());
    }
  }
}
