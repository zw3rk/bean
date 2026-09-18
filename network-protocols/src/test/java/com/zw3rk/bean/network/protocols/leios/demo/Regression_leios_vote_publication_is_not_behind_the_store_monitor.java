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

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Publishing votes must never wait on the <b>store monitor</b> — the lock-order rule that makes the
 * vote seed safe to reach from the caster.
 *
 * <p><b>The hazard.</b> {@code LeiosProducerService.tryVote} calls {@link
 * LeiosRelayStore#publishOwnVotes} from inside the producer's committee-lifecycle READ lock, so any
 * lock the publication takes becomes an edge {@code committee lifecycle} → {@code that lock}. The
 * store monitor is the one lock that must never be that edge: {@link LeiosRelayStore#putTxs} holds
 * it across the {@code EbTxSlotObserver} callback, which in the live wiring persists a whole EB
 * transaction closure to disk. Put the caster behind it and a lifecycle READER parks on an
 * I/O-bounded hold; a FAIR writer — the epoch committee refresh — cannot preempt an existing
 * reader, so an epoch boundary waits on a disk write. That is the same starvation shape the
 * ordered-drain split was built to avoid, arriving by a different door.
 *
 * <p>It is also the near miss this file exists to pin. The vote seed was introduced with its state
 * guarded by the store monitor ({@code rememberForSeeding} was {@code synchronized}), which put the
 * PEER-forward path behind the persist already; wiring the caster in the same way would have
 * extended it to the path that runs under the lifecycle lock. The seed now has its own leaf
 * monitor, taken across the seed entry and the log append together and across nothing else.
 *
 * <p>The test holds the store monitor open from inside the observer and requires both publishers to
 * complete anyway. It publishes from its OWN thread and waits with a bound, rather than leaning on
 * {@code @Timeout}: a thread blocked on {@code monitorenter} is not interruptible, so a bare
 * {@code @Timeout} would report the failure and then leave the worker JVM wedged — the guard would
 * cost more to fail than the bug it guards. Here the wait expires, the hold is released in a
 * {@code finally}, every thread unwinds, and the assertion names what happened.
 */
final class Regression_leios_vote_publication_is_not_behind_the_store_monitor {

  private static byte[] h(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed + i);
    }
    return b;
  }

  @Test
  @Timeout(60)
  void neitherPublisherWaitsOnAnEbClosurePersistHoldingTheStoreMonitor() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosNotifyServer.Source attached = store.voteNotificationSource();

    CountDownLatch insidePersist = new CountDownLatch(1);
    CountDownLatch releasePersist = new CountDownLatch(1);
    store.setEbTxObserver(
        (slot, ebHash, txs) -> {
          insidePersist.countDown();
          try {
            releasePersist.await(); // stands in for the durable write, under the store monitor
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
          }
        });

    Thread persist =
        new Thread(
            () -> store.putTxs(new DemoPoint(7, h(7)), List.of(new byte[] {1, 2, 3})),
            "eb-closure-persist");
    persist.start();
    assertTrue(
        insidePersist.await(30, TimeUnit.SECONDS),
        "the EB-tx observer runs under the store monitor — if it no longer does, this guard is"
            + " measuring nothing and must be rewritten, not deleted");

    DemoLeiosNotify.Vote forwarded = new DemoLeiosNotify.Vote(h(1), 1, new byte[48]);
    DemoLeiosNotify.Vote own = new DemoLeiosNotify.Vote(h(2), 2, new byte[48]);
    CountDownLatch published = new CountDownLatch(1);
    Thread publisher =
        new Thread(
            () -> {
              // The store monitor is held for the whole of this body. Both publications — the
              // peer-forward path and the caster's — must complete regardless.
              store.putVotes(List.of(forwarded));
              if (store.publishOwnVotes(List.of(own), null)) {
                store.drainRemainder();
              }
              published.countDown();
            },
            "vote-publisher");
    publisher.start();
    boolean completed = published.await(20, TimeUnit.SECONDS);
    releasePersist.countDown();
    persist.join();
    publisher.join();
    assertTrue(
        completed,
        "a vote publication blocked behind the EB-closure persist: the store monitor is on the"
            + " vote path again, and with it the committee→store lock edge");

    assertEquals(
        List.of(forwarded),
        ((DemoLeiosNotify.Votes) attached.next()).votes(),
        "the forwarded batch was published, not merely unblocked");
    assertEquals(
        List.of(own),
        ((DemoLeiosNotify.Votes) attached.next()).votes(),
        "and so was ours, in publication order");
  }
}
