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
package com.zw3rk.bean.network.protocols.leios.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A vote batch published while a subscription is being opened must reach that subscriber
 * <b>exactly once</b> — never missing, never duplicated.
 *
 * <p>{@link LeiosRelayStore#notificationSource()} hands a new subscriber two things: a SEED of what
 * was published just before it arrived, and a CURSOR into the shared notification log for
 * everything after. A batch must land on exactly one side of that line. Miss both and the
 * subscriber never sees it — the magic-164 vote loss, where a 280 ms reconnect cycle meant almost
 * every batch this node cast was published while no session was pulling. Land on both and the
 * subscriber is sent it twice, paying a wire round trip inside a four-slot window for a message its
 * tally will discard.
 *
 * <p>Each publisher used to fail one side of that, in opposite directions, because the seed entry
 * and the log position were separate steps:
 *
 * <ul>
 *   <li>{@code putVotes} remembered the batch for seeding and THEN appended it, in two separate
 *       critical sections. A subscribe that landed between them was seeded the batch AND started
 *       behind it — a DUPLICATE.
 *   <li>{@code publishOwnVotes} only appended: it never remembered at all. A subscribe that landed
 *       after the append was seeded nothing and started ahead of it — a MISS, and a permanent one.
 * </ul>
 *
 * <p>Both are now one step against the subscribe, so neither window exists. The two tests drive the
 * two publishers into their own window deterministically, rather than hoping a stress loop lands
 * in it: the peer path is released from inside the store's injected clock (which the publication
 * reads, so the subscriber is woken exactly when the publication is in flight), and the own-vote
 * path from inside its {@link LeiosRelayStore.OwnVoteDelivery} (which runs at the published
 * position, so the subscriber arrives strictly after the append — the losing side of the old race).
 */
final class Regression_leios_vote_publication_races_a_subscribe {

  /**
   * Batch size. Large deliberately: the two-step publication's window is the work between the two
   * steps, and a {@code Votes} record copies its list, so a big batch makes the window wide enough
   * that the race resolves the same way every run instead of once in a few thousand.
   */
  private static final int BATCH_VOTES = 60_000;

  /** Iterations of the peer-path race; the window is timing-dependent, one crossing is enough. */
  private static final int ITERATIONS = 16;

  private static byte[] h(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed + i);
    }
    return b;
  }

  /** A mutable list, so {@code List.copyOf} inside the {@code Votes} record really copies. */
  private static List<DemoLeiosNotify.Vote> batch(int size) {
    List<DemoLeiosNotify.Vote> votes = new ArrayList<>(size);
    for (int i = 0; i < size; i++) {
      votes.add(new DemoLeiosNotify.Vote(h(i), i % 65_536, new byte[48]));
    }
    return votes;
  }

  /**
   * How many times the raced batch reached {@code source}. Terminated by a one-vote batch published
   * after the race, which the subscriber is guaranteed to see (its cursor predates it), so the
   * count is complete and the read never blocks forever.
   */
  private static int deliveries(DemoLeiosNotifyServer.Source source) throws InterruptedException {
    int seen = 0;
    for (; ; ) {
      DemoLeiosNotify.Votes votes = (DemoLeiosNotify.Votes) source.next();
      if (votes.votes().size() != BATCH_VOTES) {
        return seen; // the terminator
      }
      seen++;
    }
  }

  @Test
  @Timeout(300)
  void aPeerBatchRacingASubscribeIsDeliveredExactlyOnce() throws Exception {
    List<DemoLeiosNotify.Vote> votes = batch(BATCH_VOTES);
    for (int iteration = 0; iteration < ITERATIONS; iteration++) {
      CountDownLatch publishing = new CountDownLatch(1);
      // The store's clock seam doubles as the publication's own starting gun: it is read while the
      // batch is being published, so a subscriber released here is racing the publication itself.
      LeiosRelayStore store =
          new LeiosRelayStore(
              () -> {
                publishing.countDown();
                return System.currentTimeMillis();
              });

      AtomicReference<DemoLeiosNotifyServer.Source> source = new AtomicReference<>();
      Thread subscriber =
          new Thread(
              () -> {
                try {
                  assertTrue(publishing.await(30, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                  return;
                }
                source.set(store.voteNotificationSource());
              },
              "racing-subscriber");
      subscriber.start();
      store.putVotes(votes);
      subscriber.join();

      store.putVotes(List.of(new DemoLeiosNotify.Vote(h(1), 1, new byte[48]))); // terminator
      assertEquals(
          1,
          deliveries(source.get()),
          "iteration "
              + iteration
              + ": a forwarded batch racing a subscribe must be delivered exactly once");
    }
  }

  @Test
  @Timeout(120)
  void ourOwnBatchRacingASubscribeIsDeliveredExactlyOnce() throws Exception {
    List<DemoLeiosNotify.Vote> votes = batch(BATCH_VOTES);
    LeiosRelayStore store = new LeiosRelayStore();

    CountDownLatch appended = new CountDownLatch(1);
    AtomicReference<DemoLeiosNotifyServer.Source> source = new AtomicReference<>();
    Thread subscriber =
        new Thread(
            () -> {
              try {
                assertTrue(appended.await(30, TimeUnit.SECONDS));
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
              }
              source.set(store.voteNotificationSource());
            },
            "racing-subscriber");
    subscriber.start();

    // The ordered delivery runs at the batch's PUBLISHED position, i.e. after the append — which is
    // exactly where the old code stopped caring about the batch. Releasing the subscriber from here
    // puts it on the losing side of the race by construction, not by luck.
    boolean drainOwed =
        store.publishOwnVotes(
            votes,
            notifyObserver -> {
              appended.countDown();
              notifyObserver.run();
            });
    if (drainOwed) {
      store.drainRemainder();
    }
    subscriber.join();

    store.putVotes(List.of(new DemoLeiosNotify.Vote(h(2), 2, new byte[48]))); // terminator
    assertEquals(
        1,
        deliveries(source.get()),
        "a batch this node cast, racing a subscribe, must be delivered exactly once");
  }
}
