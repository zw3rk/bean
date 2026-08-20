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
package com.zw3rk.bean.network.protocols.leios.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotifyServer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The vote observer must NOT run while {@link LeiosRelayStore}'s monitor is held.
 *
 * <p><b>The defect.</b> {@code putVotes} was {@code synchronized} <em>around</em> {@code
 * voteObserver.accept(votes)}, so every observer ran with the store monitor held. The live wiring
 * ({@code FullNodeMain}) points that observer at {@code LeiosProducerService.onDemoVotes}, which
 * takes the producer's committee-lifecycle READ lock — so the store monitor became an edge in the
 * lifecycle lock graph:
 *
 * <pre>
 *   caster   holds {lifecycle read}   wants  store monitor   (it is publishing its own vote)
 *   follower holds {store monitor}    wants  lifecycle read  (blocked: the lock is FAIR and a
 *                                                             refresh is queued ahead of it)
 *   refresh                           wants  lifecycle write (blocked by the caster)
 * </pre>
 *
 * <p>That cycle is a permanent wedge of the whole vote path, and it is the reason the producer
 * used to publish its votes AFTER releasing the read lock — a workaround that let a vote naming a
 * SUPERSEDED seat go out after a committee refresh. The root fix is here: the ordered broadcast
 * stays inside the monitor (subscribers must see one agreed order), the observer callback moves
 * out. {@code voteObserver} is already {@code volatile}, so reading it off the monitor is safe.
 *
 * <p><b>Deterministic, not raced.</b> From inside the observer — the exact point the defect puts
 * under the monitor — a second thread calls a {@code synchronized} store method and must COMPLETE.
 * Under the monitor it cannot, and the join times out; off the monitor it returns immediately. No
 * timing window decides the outcome.
 */
final class Regression_leios_vote_observer_off_the_store_monitor {

  private static byte[] h(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed + i);
    }
    return b;
  }

  /** A refresh is microseconds; ten seconds is a five-orders-of-magnitude margin. */
  private static final long PROGRESS_BUDGET_MILLIS = 10_000;

  @Test
  @DisplayName("(-) the vote observer must not hold the store monitor — that is the deadlock edge")
  void theVoteObserverMustNotRunUnderTheStoreMonitor() throws InterruptedException {
    LeiosRelayStore store = new LeiosRelayStore();
    AtomicBoolean observed = new AtomicBoolean();
    AtomicBoolean otherThreadEntered = new AtomicBoolean();
    // Captured INSIDE the observer. Reading the flag after putVotes returns would read it after
    // the monitor was released, when a blocked probe has just been let through — a test that can
    // only pass.
    AtomicBoolean enteredWhileTheObserverRan = new AtomicBoolean();

    store.setVoteObserver(
        votes -> {
          observed.set(true);
          // Stand in for the follow thread that, in production, is inside putVotes while the
          // caster holds the lifecycle read lock. Any `synchronized` store method will do; this
          // one has no side effect beyond registering a subscriber.
          Thread other =
              new Thread(
                  () -> {
                    store.notificationSource();
                    otherThreadEntered.set(true);
                  },
                  "store-monitor-probe");
          other.start();
          try {
            other.join(PROGRESS_BUDGET_MILLIS);
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
          }
          enteredWhileTheObserverRan.set(otherThreadEntered.get());
        });

    store.putVotes(List.of(new DemoLeiosNotify.Vote(h(1), 0, new byte[48])));

    assertTrue(observed.get(), "precondition: the observer ran at all");
    assertTrue(
        enteredWhileTheObserverRan.get(),
        "another thread must be able to enter the store while the vote observer runs — holding the"
            + " store monitor across the callback is the edge that closes the three-way deadlock"
            + " between a vote caster, a follow thread and a queued committee refresh");
  }

  /**
   * (+) The guard against over-correcting: moving the callback out must not move the BROADCAST out.
   * Subscribers see offers and votes in one agreed order, and that ordering is what the monitor is
   * for.
   */
  @Test
  @DisplayName("(+) the ordered broadcast stays inside the monitor — subscribers keep one order")
  void theBroadcastStaysOrderedInsideTheMonitor() throws InterruptedException {
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosNotifyServer.Source a = store.notificationSource();
    DemoLeiosNotifyServer.Source b = store.notificationSource();

    DemoLeiosFetch.Block eb =
        new DemoLeiosFetch.Block(List.of(new DemoLeiosFetch.TxRef(h(2), 5)));
    DemoPoint point = new DemoPoint(9, eb.computeEbHash());

    List<String> seenByTheObserver = new CopyOnWriteArrayList<>();
    store.setVoteObserver(votes -> seenByTheObserver.add("votes:" + votes.size()));

    store.putEb(point, eb);
    store.putVotes(List.of(new DemoLeiosNotify.Vote(point.ebHash(), 0, new byte[48])));
    store.putTxs(point, List.of(new byte[] {1}));

    for (DemoLeiosNotifyServer.Source s : List.of(a, b)) {
      assertEquals(DemoLeiosNotify.BlockOffer.class, s.next().getClass());
      assertEquals(DemoLeiosNotify.Votes.class, s.next().getClass());
      assertEquals(DemoLeiosNotify.BlockTxsOffer.class, s.next().getClass());
    }
    assertEquals(List.of("votes:1"), seenByTheObserver, "the observer still sees every batch once");
  }
}
