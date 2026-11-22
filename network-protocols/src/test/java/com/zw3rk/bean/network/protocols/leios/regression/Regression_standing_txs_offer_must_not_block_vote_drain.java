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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetchServer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotifyServer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosClosurePuller;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosEbFollower;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression (N-TXS, adversarial review 2026-09-18) — <b>a standing {@code BlockTxsOffer} whose
 * closure the peer never serves must not hold the next {@code Votes} item past the vote window</b>.
 *
 * <p>The notify loop drains ONE item at a time: an offer's closure pull and the vote batch behind
 * it share a thread. The pull was bounded only by {@link
 * LeiosEbFollower#TARGETED_REPLY_TIMEOUT_NANOS} (10 s) <em>per reply</em>, while the Leios vote
 * window is {@code [announce+3, announce+7]} — about 4 s on 1 s slots. One silent peer therefore
 * cost more than twice the whole window, and every vote queued behind it arrived too late to be
 * worth anything: lost on-chain credit. It also negated the own-vote seeding fix, whose whole point
 * is that a reconnecting subscriber gets the votes it missed <em>promptly</em> — those seeded votes
 * queue behind exactly this pull.
 *
 * <p>The fix keeps the standing on-offer pull (it is the cheapest in-window route — the link is
 * already open to a peer that has just declared it holds the closure, and it is the only route a
 * puller-less caller has) but caps the WHOLE pull at {@link
 * LeiosEbFollower#STANDING_OFFER_PULL_BUDGET_NANOS}, the same in-window budget the ladder gives a
 * rung that can still make the vote window. Whatever the budget does not finish is escalated to the
 * throwaway ladder, off this thread.
 *
 * <p>A per-reply bound is NOT enough and is why this survived WP15: {@code pullClosure} issues up
 * to {@code MAX_CLOSURE_ATTEMPTS} rounds of byte-budgeted batches, so a peer that answers each
 * batch slowly-but-in-time still blocks for the sum.
 */
final class Regression_standing_txs_offer_must_not_block_vote_drain {

  /**
   * The Leios vote window: {@code lHdrWaitSlots=3} + {@code lVoteWindowSlots=4}, TooLate iff {@code
   * now > announce+7}, 1 s slots (upstream {@code LeiosVoting.hs:84-91,170}).
   */
  private static final long VOTE_WINDOW_MILLIS = 4_000;

  /** A connected loopback TCP mux pair (the Regression_126 pattern). */
  private static final class Muxes implements AutoCloseable {
    final Mux client;
    final Mux server;
    private final ServerSocket listener;
    private final Socket clientSocket;
    private final Socket serverSocket;

    Muxes() throws IOException {
      listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
      clientSocket = new Socket(listener.getInetAddress(), listener.getLocalPort());
      serverSocket = listener.accept();
      client =
          new Mux(new StreamBearer(clientSocket.getInputStream(), clientSocket.getOutputStream()));
      server =
          new Mux(new StreamBearer(serverSocket.getInputStream(), serverSocket.getOutputStream()));
      client.start();
      server.start();
    }

    @Override
    public void close() throws IOException {
      client.close();
      server.close();
      clientSocket.close();
      serverSocket.close();
      listener.close();
    }
  }

  /** A notify source that emits exactly the given notifications, then {@code Done}. */
  private static DemoLeiosNotifyServer.Source scripted(DemoLeiosNotify... notifications) {
    BlockingQueue<DemoLeiosNotify> queue = new LinkedBlockingQueue<>();
    for (DemoLeiosNotify n : notifications) {
      queue.add(n);
    }
    queue.add(new DemoLeiosNotify.Done());
    return queue::take;
  }

  private static List<byte[]> txs(int count, int tag) {
    List<byte[]> out = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      out.add(new byte[] {(byte) i, (byte) tag, 0x77});
    }
    return out;
  }

  private static DemoLeiosFetch.Block ebOver(List<byte[]> bodies) {
    List<DemoLeiosFetch.TxRef> refs = new ArrayList<>(bodies.size());
    for (byte[] tx : bodies) {
      refs.add(new DemoLeiosFetch.TxRef(Blake2b.hash256(tx), tx.length));
    }
    return new DemoLeiosFetch.Block(refs);
  }

  private static DemoLeiosNotify.Vote vote(DemoPoint point, int voterId) {
    return new DemoLeiosNotify.Vote(point.ebHash(), voterId, flaggedSig());
  }

  /**
   * <b>−</b> The peer offers the closure and then goes silent on the {@code BlockTxsRequest}. The
   * {@code Votes} item right behind that offer must still reach the store inside the vote window;
   * before the fix it waited out the 10 s targeted deadline, 2.5× the window.
   */
  @Test
  @Timeout(90)
  void aSilentTxsReplyMustNotHoldTheNextVotesItemPastTheVoteWindow() throws Exception {
    List<byte[]> bodies = txs(3, 0xC0);
    DemoLeiosFetch.Block eb = ebOver(bodies);
    DemoPoint point = new DemoPoint(1_777_001, eb.computeEbHash());

    LeiosRelayStore consumer = new LeiosRelayStore();
    CountDownLatch votesDeposited = new CountDownLatch(1);
    consumer.setVoteObserver(v -> votesDeposited.countDown());

    AtomicBoolean running = new AtomicBoolean(true);
    // The peer never answers the closure request; released only at teardown so the responder
    // thread can exit. A controllable reply, not a sleep: the assertion is about WHEN the votes
    // land relative to a reply that never comes.
    CountDownLatch releaseTxsReply = new CountDownLatch(1);
    AtomicInteger ladderDials = new AtomicInteger();

    try (Muxes m = new Muxes();
        LeiosClosurePuller puller =
            new LeiosClosurePuller(
                (pt, timeout) -> {
                  ladderDials.incrementAndGet();
                  return false; // the ladder must not secretly deposit the closure for us
                },
                consumer,
                running::get)) {
      Thread.ofVirtual()
          .start(
              () -> {
                MuxChannel ch = m.server.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID);
                try {
                  while (running.get()) {
                    switch (DemoLeiosFetch.decode(ch.receiveItem())) {
                      case DemoLeiosFetch.BlockRequest req -> ch.send(eb.encode());
                      case DemoLeiosFetch.BlockTxsRequest req ->
                          releaseTxsReply.await(); // the silent peer (#126 skip semantics)
                      default -> {}
                    }
                  }
                } catch (InterruptedException | RuntimeException done) {
                  // link torn down at test end
                }
              });
      Thread.ofVirtual()
          .start(
              () ->
                  new DemoLeiosNotifyServer(
                          m.server.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID),
                          scripted(
                              new DemoLeiosNotify.BlockTxsOffer(point),
                              new DemoLeiosNotify.Votes(List.of(vote(point, 11)))))
                      .serve(running::get));

      long startNanos = System.nanoTime();
      Thread follower =
          Thread.ofVirtual()
              .start(
                  () ->
                      LeiosEbFollower.followInto(
                          m.client.channel(DemoLeiosNotify.MINI_PROTOCOL_ID),
                          m.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
                          consumer,
                          8,
                          // The PRODUCTION per-reply deadline: the point of the fix is that the
                          // standing on-offer pull is bounded by the vote window regardless of it.
                          LeiosEbFollower.TARGETED_REPLY_TIMEOUT_NANOS,
                          puller));

      boolean inWindow = votesDeposited.await(VOTE_WINDOW_MILLIS, TimeUnit.MILLISECONDS);
      long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000;
      assertTrue(
          inWindow,
          "the Votes item behind a silent txs offer must be deposited inside the "
              + VOTE_WINDOW_MILLIS
              + "ms vote window; it took at least "
              + elapsedMillis
              + "ms (the 10s targeted deadline is 2.5x the window — the vote is worthless by"
              + " then)");
      assertFalse(consumer.hasTxs(point), "the silent peer served no closure — nothing deposited");

      // Closure acquisition still happens: the standing pull gave up inside its budget and handed
      // the point to the throwaway ladder (off this thread), exactly as an incomplete pull always
      // did. Without this the fix would trade vote latency for lost closures.
      // Bounded by time, not by 200 polls: a loaded 2-vCPU runner may not schedule it in 5 s.
      long ladderDeadline = System.nanoTime() + 20_000_000_000L;
      while (ladderDials.get() == 0 && System.nanoTime() < ladderDeadline) {
        Thread.sleep(25);
      }
      assertTrue(
          ladderDials.get() > 0,
          "the unfinished closure must escalate to the throwaway ladder, not be dropped");
      follower.join(java.time.Duration.ofSeconds(30));
    } finally {
      running.set(false);
      releaseTxsReply.countDown();
    }
  }

  /**
   * <b>+</b> A txs offer whose closure the peer serves at once still deposits it on the standing
   * link, still reports the {@code OFFER} acquisition path, and needs no ladder dial — the budget
   * bounds the slow case without changing the fast one.
   */
  @Test
  @Timeout(45)
  void anImmediatelyCompleteTxsOfferStillDepositsItsClosure() throws Exception {
    List<byte[]> bodies = txs(6, 0xD0);
    DemoLeiosFetch.Block eb = ebOver(bodies);
    DemoPoint point = new DemoPoint(1_777_101, eb.computeEbHash());
    LeiosRelayStore upstream = new LeiosRelayStore();
    upstream.putEb(point, eb);
    upstream.putTxs(point, bodies);

    LeiosRelayStore consumer = new LeiosRelayStore();
    AtomicBoolean running = new AtomicBoolean(true);
    AtomicInteger ladderDials = new AtomicInteger();
    List<String> acquisitions = new java.util.concurrent.CopyOnWriteArrayList<>();

    try (Muxes m = new Muxes();
        LeiosClosurePuller puller =
            new LeiosClosurePuller(
                (pt, timeout) -> {
                  ladderDials.incrementAndGet();
                  return false;
                },
                consumer,
                running::get)) {
      puller.setListener(
          new LeiosClosurePuller.AcquisitionListener() {
            @Override
            public void closureAcquired(DemoPoint p, String path) {
              acquisitions.add(p.slot() + ":" + path);
            }
          });
      Thread.ofVirtual()
          .start(
              () ->
                  new DemoLeiosFetchServer(
                          m.server.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID), upstream)
                      .serve(running::get));
      Thread.ofVirtual()
          .start(
              () ->
                  new DemoLeiosNotifyServer(
                          m.server.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID),
                          scripted(
                              new DemoLeiosNotify.BlockTxsOffer(point),
                              new DemoLeiosNotify.Votes(List.of(vote(point, 12)))))
                      .serve(running::get));

      LeiosEbFollower.Stats stats =
          LeiosEbFollower.followInto(
              m.client.channel(DemoLeiosNotify.MINI_PROTOCOL_ID),
              m.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
              consumer,
              8,
              LeiosEbFollower.TARGETED_REPLY_TIMEOUT_NANOS,
              puller);

      assertTrue(consumer.hasTxs(point), "the on-offer standing pull completed the closure");
      assertEquals(6, stats.verifiedTxs(), "every referenced tx was pulled and hash-verified");
      assertEquals(1, stats.votesStored(), "the Votes item behind it was drained too");
      List<byte[]> deposited = consumer.txsFor(point.slot(), point.ebHash()).orElseThrow();
      assertEquals(6, deposited.size(), "the COMPLETE closure is at the fold/serve populate point");
      assertArrayEquals(bodies.get(5), deposited.get(5), "in reference order");
      assertEquals(
          List.of(point.slot() + ":OFFER"),
          acquisitions,
          "the standing on-offer pull still reports the OFFER acquisition path");
      assertEquals(0, ladderDials.get(), "a closure the standing link got needs no throwaway dial");
    } finally {
      running.set(false);
    }
  }

  /** A 48-byte vote signature carrying the compressed-G1 flag, which the vote decoder requires. */
  private static byte[] flaggedSig() {
    byte[] sig = new byte[48];
    sig[0] = (byte) 0x80;
    return sig;
  }
}
