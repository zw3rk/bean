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

import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotifyServer;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A vote batch has ONE publication sequence, and every consumer follows it: the downstream
 * subscribers AND the publisher's own local delivery.
 *
 * <p><b>The defect.</b> {@code putVotes} broadcast to the subscriber queues under the store monitor
 * and then invoked {@code voteObserver} <em>outside</em> it. Two concurrent callers therefore
 * agreed on the broadcast order (the monitor serialises it) and disagreed on the callback order:
 * the caller that broadcast FIRST could be overtaken between releasing the monitor and reaching the
 * callback, so subscribers saw A→B while the local observer saw B→A.
 *
 * <p>That is not a cosmetic difference. The local consumer in production is the producer's respin
 * tally, and the tally is ORDER-DEPENDENT: the first accepted claimed seat owns the certificate bit
 * ({@code LeiosVoteTally.offer} → {@code countedSigners}), and a later vote from the same signer
 * under a different claimed seat is deduplicated away. A local inversion therefore keeps a bit its
 * peers dropped, and the certificate this node assembles fails verification on the nodes that saw
 * the safe order — while every subscriber it forwarded to saw exactly that safe order.
 *
 * <p><b>The fix</b> makes the ordering STRUCTURAL rather than lock-enforced: one append-only linked
 * notification log, a lock-free append, and every consumer (each subscriber, and the single elected
 * local drainer) walking that same chain. There is no second sequence to disagree with.
 *
 * <p><b>Deterministic, not raced.</b> The inversion is forced, not waited for. From INSIDE the
 * delivery of the first batch, a second batch is published on another thread and that publishing
 * call is JOINED. Under the defect, publishing runs the callback synchronously, so the join cannot
 * return until B has been delivered — B lands before A and the order inverts, every run. Under the
 * fix the publishing call appends and returns (a drainer is already elected), so the join returns
 * without B having been delivered, and B is delivered after A by the one drainer that owns the log.
 * No sleep, no timing window, and — importantly — no callback ever waits on another callback, which
 * an ordered single-drainer design would (correctly) never satisfy.
 */
final class Regression_leios_vote_delivery_order_matches_broadcast {

  /** A hang guard, never a timing gate: every wait below is state-driven. */
  private static final long JOIN_BUDGET_MILLIS = 30_000;

  private static byte[] h(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed + i);
    }
    return b;
  }

  /** One batch, tagged by its single vote's {@code voter_id} so a sequence is readable. */
  private static List<DemoLeiosNotify.Vote> batch(int tag) {
    return List.of(new DemoLeiosNotify.Vote(h(1), tag, new byte[48]));
  }

  /** The tag of the batch a notification/callback carries. */
  private static int tagOf(List<DemoLeiosNotify.Vote> votes) {
    return votes.get(0).voterId();
  }

  /** The next {@code count} vote batches a subscriber is offered, as tags, in its own order. */
  private static List<Integer> subscribedTags(DemoLeiosNotifyServer.Source source, int count)
      throws InterruptedException {
    List<Integer> tags = new ArrayList<>(count);
    while (tags.size() < count) {
      DemoLeiosNotify notification = source.next();
      if (notification instanceof DemoLeiosNotify.Votes votes) {
        tags.add(tagOf(votes.votes()));
      }
    }
    return tags;
  }

  @Test
  @Timeout(60)
  @DisplayName("(-) the local delivery order must be the subscriber broadcast order, not its inverse")
  void theLocalDeliveryOrderMustMatchTheBroadcastOrder() throws InterruptedException {
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosNotifyServer.Source subscriber = store.notificationSource();

    List<Integer> delivered = new CopyOnWriteArrayList<>();
    AtomicReference<Throwable> failure = new AtomicReference<>();
    CountDownLatch inFirstDelivery = new CountDownLatch(1);

    store.setVoteObserver(
        votes -> {
          int tag = tagOf(votes);
          if (tag == 0 && inFirstDelivery.getCount() > 0) {
            inFirstDelivery.countDown();
            // Publish the SECOND batch from another thread and wait for that publishing call to
            // RETURN — not for its delivery. Under the defect the publish runs the callback itself,
            // so returning means batch 1 was already delivered, ahead of batch 0. Under the fix the
            // publish appends and hands the delivery to the drainer that is running this very
            // callback, so returning proves nothing was delivered out of order.
            Thread other =
                new Thread(() -> store.putVotes(batch(1)), "second-vote-publisher");
            other.setDaemon(true);
            other.start();
            try {
              other.join(JOIN_BUDGET_MILLIS);
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
              failure.compareAndSet(null, interrupted);
            }
            if (other.isAlive()) {
              failure.compareAndSet(
                  null, new AssertionError("a concurrent publisher never returned from putVotes"));
            }
          }
          delivered.add(tag);
        });

    store.putVotes(batch(0));

    if (failure.get() != null) {
      throw new AssertionError("the concurrent publisher failed", failure.get());
    }
    assertEquals(
        List.of(0, 1),
        subscribedTags(subscriber, 2),
        "precondition: the subscriber's own order is the publication order");
    assertEquals(
        List.of(0, 1),
        List.copyOf(delivered),
        "the local delivery ran the batches in the order "
            + delivered
            + " while every subscriber was given them in the order [0, 1] — a local inversion keeps"
            + " a certificate bit the peers dropped, so this node assembles a certificate the nodes"
            + " that saw the published order reject");
  }

  /**
   * (+) The same property under real concurrency: many publishers, one log. Every subscriber and
   * the local delivery must produce the SAME sequence — not merely the same set.
   *
   * <p>This one is a stress, not a proof: it fails the defect only when the interleaving actually
   * inverts. It is here for breadth (many publishers, two subscribers), with the deterministic
   * statement of the rule above.
   */
  @Test
  @Timeout(120)
  @DisplayName("(+) concurrent publishers: every subscriber and the local delivery see one order")
  void concurrentPublishersProduceOneOrderForEveryone() throws InterruptedException {
    final int publishers = 8;
    final int perPublisher = 250;
    final int total = publishers * perPublisher;

    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosNotifyServer.Source a = store.notificationSource();
    DemoLeiosNotifyServer.Source b = store.notificationSource();

    List<Integer> delivered = new CopyOnWriteArrayList<>();
    store.setVoteObserver(votes -> delivered.add(tagOf(votes)));

    CountDownLatch start = new CountDownLatch(1);
    List<Thread> threads = new ArrayList<>(publishers);
    for (int p = 0; p < publishers; p++) {
      final int base = p * perPublisher;
      Thread t =
          new Thread(
              () -> {
                try {
                  start.await();
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                  return;
                }
                for (int i = 0; i < perPublisher; i++) {
                  store.putVotes(batch(base + i));
                }
              },
              "vote-publisher-" + p);
      t.setDaemon(true);
      threads.add(t);
      t.start();
    }
    start.countDown();
    for (Thread t : threads) {
      t.join(JOIN_BUDGET_MILLIS);
    }

    // The last batch's delivery can still be in flight on another publisher's drainer; every
    // publisher has returned, so the drain is bounded and this settles at once.
    long deadline = System.nanoTime() + JOIN_BUDGET_MILLIS * 1_000_000L;
    while (delivered.size() < total && System.nanoTime() < deadline) {
      Thread.onSpinWait();
    }

    List<Integer> deliveredOrder = List.copyOf(delivered);
    assertEquals(total, deliveredOrder.size(), "every published batch is delivered exactly once");
    assertEquals(
        subscribedTags(a, total), deliveredOrder, "subscriber A and the local delivery agree");
    assertEquals(
        subscribedTags(b, total), deliveredOrder, "subscriber B and the local delivery agree");
  }
}
