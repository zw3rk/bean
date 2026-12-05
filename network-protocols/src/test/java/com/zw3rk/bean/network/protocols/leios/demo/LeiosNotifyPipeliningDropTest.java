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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * End to end against a fake upstream that behaves as the Haskell producer does (ouroboros-consensus
 * leios-prototype {@code a87815094}, {@code NodeToNode.hs:625-676}): one credit per request
 * received, refusing a request beyond the bound ({@code ExcessiveRequests}, {@code :638-639}), and
 * a vote pushed while the peer holds no credit is DROPPED ({@code :675-676}), never retried. Each
 * vote is its own {@code MsgLeiosVotes [vote]} ({@code :666}).
 *
 * <p>The measured failure on magic 164: bean, keeping one request outstanding, received at most one
 * vote per round trip per link. Depth 64 must deliver the whole burst; depth 1 — today — must not.
 */
final class LeiosNotifyPipeliningDropTest {

  private static final int BURSTS = 10;
  private static final int VOTES_PER_BURST = 20;

  private static DemoLeiosNotify.Vote vote(int n) {
    byte[] rbHash = new byte[32];
    rbHash[0] = (byte) (n >> 8);
    rbHash[1] = (byte) n;
    byte[] sig = new byte[48];
    java.util.Arrays.fill(sig, (byte) n);
    sig[0] |= (byte) 0x80; // the vote decoder requires the compressed-G1 flag
    return new DemoLeiosNotify.Vote(rbHash, n & 0xFFFF, sig);
  }

  /** The upstream producer's credit discipline, on the responder side of a loopback link. */
  static final class DroppingUpstream {
    private final MuxChannel channel;
    private final int bound;
    private int credits;
    private int maxCredits;
    private boolean excessive;
    int delivered;
    int dropped;

    DroppingUpstream(MuxChannel channel, int bound) {
      this.channel = channel;
      this.bound = bound;
      Thread.ofVirtual().name("dropping-upstream-reader").start(this::readRequests);
    }

    private void readRequests() {
      try {
        while (true) {
          DemoLeiosNotify m = DemoLeiosNotify.decode(channel.receiveItem());
          if (m instanceof DemoLeiosNotify.RequestNext) {
            synchronized (this) {
              if (credits == bound) {
                excessive = true; // upstream: throwIO MkExnLeiosNotifyExcessiveRequests
              } else {
                credits++;
                maxCredits = Math.max(maxCredits, credits);
              }
              notifyAll();
            }
          }
        }
      } catch (MuxException closed) {
        // the link ended
      }
    }

    /** Wait (bounded) until the consumer holds at least {@code n} credits here. */
    synchronized void awaitCredits(int n) throws InterruptedException {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (credits < n && System.nanoTime() < deadline) {
        wait(50);
      }
    }

    /** Push {@code m} if a credit is held, else drop it: the upstream pump. */
    synchronized boolean push(DemoLeiosNotify m) {
      if (credits == 0) {
        dropped++;
        return false;
      }
      credits--;
      delivered++;
      channel.send(m.encode(WireGeneration.W36));
      return true;
    }

    /**
     * Push a whole burst with no request admitted in between — what a broadcast does when its votes
     * land faster than one round trip (deterministic here; upstream's pump runs one STM transaction
     * per vote, so in reality a request can slip in, which only helps depth 1).
     */
    synchronized void pushBurst(List<DemoLeiosNotify> burst) {
      for (DemoLeiosNotify m : burst) {
        push(m);
      }
    }

    synchronized int maxCredits() {
      return maxCredits;
    }

    synchronized boolean excessive() {
      return excessive;
    }
  }

  /** Votes the intake link delivered to the store over BURSTS bursts, at {@code depth}. */
  private static int intakeVotesDelivered(int depth, AtomicReference<DroppingUpstream> seen)
      throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    AtomicInteger deposited = new AtomicInteger();
    store.setVoteObserver(batch -> deposited.addAndGet(batch.size()));
    LeiosOfferBook book = new LeiosOfferBook();
    LeiosClosureSource source = new LeiosClosureSource("upstream.test", 3001, 164);
    try (LeiosNotifyLoopback link = new LeiosNotifyLoopback()) {
      DroppingUpstream upstream =
          new DroppingUpstream(link.producer(), LeiosNotifyWindow.MAX_DEPTH);
      seen.set(upstream);
      LeiosNotifyWindow window = new LeiosNotifyWindow(depth, null);
      Thread consumer =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try {
                      LeiosOfferIntake.drain(
                          link.consumer(),
                          source,
                          store,
                          book,
                          LeiosVoteDedupGate.DISABLED,
                          Integer.MAX_VALUE,
                          null,
                          LeiosVoteTrace.Hop.OFF,
                          WireGeneration.W36,
                          new LeiosOfferDiscipline.Receiver(LeiosOfferDiscipline.ORIGIN),
                          window);
                    } catch (MuxException closed) {
                      // the test ends the link
                    }
                  });
      int n = 0;
      for (int burst = 0; burst < BURSTS; burst++) {
        // The consumer has had time to (re)fill: each burst meets the full window it keeps.
        upstream.awaitCredits(depth);
        List<DemoLeiosNotify> burstVotes = new ArrayList<>();
        for (int i = 0; i < VOTES_PER_BURST; i++) {
          burstVotes.add(new DemoLeiosNotify.Votes(List.of(vote(n++))));
        }
        upstream.pushBurst(burstVotes);
        awaitAtLeast(deposited, upstream.delivered);
      }
      link.client.close();
      consumer.join(5_000);
    }
    return deposited.get();
  }

  private static void awaitAtLeast(AtomicInteger counter, int n) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (counter.get() < n && System.nanoTime() < deadline) {
      Thread.sleep(5);
    }
  }

  @Test
  @Timeout(120)
  @DisplayName("(-) depth 1, today: one vote per burst gets through, the rest are dropped upstream")
  void depthOneLosesTheBurst() throws Exception {
    AtomicReference<DroppingUpstream> upstream = new AtomicReference<>();
    int delivered = intakeVotesDelivered(1, upstream);
    assertEquals(BURSTS, delivered, "exactly the one credit per burst");
    assertEquals(BURSTS * (VOTES_PER_BURST - 1), upstream.get().dropped);
    assertEquals(1, upstream.get().maxCredits());
  }

  @Test
  @Timeout(120)
  @DisplayName("(+) depth 64: every vote of every burst is delivered, never above the bound")
  void depth64DeliversTheBurst() throws Exception {
    AtomicReference<DroppingUpstream> upstream = new AtomicReference<>();
    int delivered = intakeVotesDelivered(64, upstream);
    assertEquals(BURSTS * VOTES_PER_BURST, delivered);
    assertEquals(0, upstream.get().dropped);
    assertEquals(64, upstream.get().maxCredits());
    assertFalse(upstream.get().excessive(), "never beyond upstream's bound");
  }

  /**
   * The standing link: an offer whose EB body never arrives (the peer does not answer the fetch)
   * followed at once by a burst of votes. Inline at depth 1 the loop sits in the body fetch for its
   * whole budget with no request outstanding, so the burst is dropped; pipelined, the fetch runs on
   * the offer worker and the votes keep draining.
   */
  private static int standingVotesDuringAStalledFetch(boolean pipelined) throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    AtomicInteger deposited = new AtomicInteger();
    store.setVoteObserver(batch -> deposited.addAndGet(batch.size()));
    int depth = pipelined ? 64 : 1;
    try (LeiosNotifyLoopback link = new LeiosNotifyLoopback();
        LeiosClosurePuller puller =
            new LeiosClosurePuller(
                (point, timeout) -> false, store, () -> true, 60_000, new long[] {60_000}, 1)) {
      // The fetch responder exists (so the mux accepts mux-19 traffic) and never answers.
      link.server.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID);
      DroppingUpstream upstream =
          new DroppingUpstream(link.producer(), LeiosNotifyWindow.MAX_DEPTH);
      LeiosNotifyWindow window = new LeiosNotifyWindow(depth, null);
      LeiosNotifyOfferWorker worker =
          pipelined
              ? new LeiosNotifyOfferWorker(
                  "test-offer-worker",
                  LeiosNotifyOfferWorker.DEFAULT_CAPACITY,
                  (point, closureOffer) ->
                      LeiosEbFollower.spillOffer(puller, store, point, closureOffer),
                  failed -> {},
                  null,
                  (t, e) -> {},
                  () -> {})
              : null;
      Thread consumer =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try {
                      LeiosEbFollower.followIntoImpl(
                          link.consumer(),
                          link.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
                          store,
                          Integer.MAX_VALUE,
                          LeiosEbFollower.TARGETED_REPLY_TIMEOUT_NANOS,
                          puller,
                          null,
                          LeiosVoteDedupGate.DISABLED,
                          LeiosVoteTrace.Hop.OFF,
                          WireGeneration.W36,
                          null,
                          null,
                          window,
                          worker);
                    } catch (MuxException closed) {
                      // the test ends the link
                    }
                  });
      upstream.awaitCredits(depth);
      upstream.push(new DemoLeiosNotify.BlockOffer(new DemoPoint(100, new byte[32]), 1_000));
      // Give the consumer the moment it needs to be inside the fetch, then the burst.
      Thread.sleep(100);
      List<DemoLeiosNotify> burst = new ArrayList<>();
      for (int i = 0; i < VOTES_PER_BURST; i++) {
        burst.add(new DemoLeiosNotify.Votes(List.of(vote(i))));
      }
      upstream.pushBurst(burst);
      // Well inside the 1.5 s standing body budget: what arrived now arrived DURING the fetch.
      Thread.sleep(500);
      int duringFetch = deposited.get();
      if (worker != null) {
        worker.close();
      }
      link.client.close();
      consumer.join(5_000);
      return duringFetch;
    }
  }

  @Test
  @Timeout(60)
  @DisplayName("(-) standing, depth 1 inline: a stalled EB-body fetch drops the vote burst")
  void standingInlineFetchDropsVotes() throws Exception {
    assertEquals(0, standingVotesDuringAStalledFetch(false));
  }

  @Test
  @Timeout(60)
  @DisplayName("(+) standing, pipelined: the fetch is off the loop and every vote arrives")
  void standingPipelinedKeepsDrainingVotes() throws Exception {
    assertEquals(VOTES_PER_BURST, standingVotesDuringAStalledFetch(true));
  }

  @Test
  @Timeout(30)
  @DisplayName("offer worker: FIFO, a full queue spills (counted), close spills what is queued")
  void offerWorkerIsBoundedAndSpills() throws Exception {
    LeiosNotifyPipelineStats stats = new LeiosNotifyPipelineStats();
    LeiosNotifyPipelineStats.Link counters = stats.connect("standing:test");
    List<Long> spilled = java.util.Collections.synchronizedList(new ArrayList<>());
    List<Long> ran = java.util.Collections.synchronizedList(new ArrayList<>());
    CountDownLatch release = new CountDownLatch(1);
    CountDownLatch started = new CountDownLatch(1);
    LeiosNotifyOfferWorker worker =
        new LeiosNotifyOfferWorker(
            "test-offer-worker",
            2,
            (point, closureOffer) -> spilled.add(point.slot()),
            failed -> {},
            counters,
            (t, e) -> {},
            () -> {});
    // Task 0 blocks the worker; 1 and 2 fill the queue; 3 finds it full.
    assertTrue(
        worker.submit(
            new LeiosNotifyOfferWorker.Task(
                new DemoPoint(0, new byte[32]),
                false,
                () -> {
                  started.countDown();
                  try {
                    release.await();
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                  }
                  ran.add(0L);
                })));
    assertTrue(started.await(5, TimeUnit.SECONDS));
    for (long slot = 1; slot <= 3; slot++) {
      long s = slot;
      worker.submit(
          new LeiosNotifyOfferWorker.Task(new DemoPoint(s, new byte[32]), true, () -> ran.add(s)));
    }
    assertEquals(List.of(3L), spilled, "the full queue spills the newest offer");
    assertEquals(1, counters.offersSpilled());
    release.countDown();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (ran.size() < 3 && System.nanoTime() < deadline) {
      Thread.sleep(5);
    }
    assertEquals(List.of(0L, 1L, 2L), ran, "FIFO");
    // A blocked worker, two queued offers, close: both are spilled, neither runs.
    CountDownLatch block = new CountDownLatch(1);
    CountDownLatch inside = new CountDownLatch(1);
    worker.submit(
        new LeiosNotifyOfferWorker.Task(
            new DemoPoint(10, new byte[32]),
            false,
            () -> {
              inside.countDown();
              try {
                block.await();
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            }));
    assertTrue(inside.await(5, TimeUnit.SECONDS));
    worker.submit(
        new LeiosNotifyOfferWorker.Task(
            new DemoPoint(11, new byte[32]), false, () -> ran.add(11L)));
    worker.submit(
        new LeiosNotifyOfferWorker.Task(new DemoPoint(12, new byte[32]), true, () -> ran.add(12L)));
    worker.close();
    assertTrue(spilled.containsAll(List.of(11L, 12L)), spilled.toString());
    assertFalse(ran.contains(11L) || ran.contains(12L));
    // After close, a submit spills at once.
    assertFalse(
        worker.submit(
            new LeiosNotifyOfferWorker.Task(new DemoPoint(13, new byte[32]), false, () -> {})));
    assertTrue(spilled.contains(13L));
  }

  @Test
  @Timeout(30)
  @DisplayName("offer worker: a task that throws ends the connection via onFailure, then spills")
  void offerWorkerFailureEndsTheConnection() throws Exception {
    AtomicReference<RuntimeException> failure = new AtomicReference<>();
    List<Long> spilled = java.util.Collections.synchronizedList(new ArrayList<>());
    CountDownLatch failed = new CountDownLatch(1);
    LeiosNotifyOfferWorker worker =
        new LeiosNotifyOfferWorker(
            "test-offer-worker",
            4,
            (point, closureOffer) -> spilled.add(point.slot()),
            e -> {
              failure.set(e);
              failed.countDown();
            },
            null,
            (t, e) -> {},
            () -> {});
    worker.submit(
        new LeiosNotifyOfferWorker.Task(
            new DemoPoint(1, new byte[32]),
            false,
            () -> {
              throw new IllegalStateException("body check failed");
            }));
    assertTrue(failed.await(5, TimeUnit.SECONDS));
    assertEquals("body check failed", failure.get().getMessage());
    worker.submit(new LeiosNotifyOfferWorker.Task(new DemoPoint(2, new byte[32]), false, () -> {}));
    worker.close();
    assertTrue(spilled.contains(2L), "a stopped worker hands offers to the ladder");
  }
}
