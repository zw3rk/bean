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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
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
 * Regression (L-BODY10S, adversarial review 2026-09-21) — <b>the EB <em>body</em> fetch on the
 * standing notify thread must be bounded by the same in-window budget the closure pull already
 * is</b>.
 *
 * <p>{@code edd538e36} (N-TXS) capped {@code pullClosure} at {@link
 * LeiosEbFollower#STANDING_OFFER_PULL_BUDGET_NANOS} and named this residual in its own commit
 * message: the {@code fetchBlockOrNull} call that runs <em>immediately before</em> it, in the same
 * branch, on the same standing thread, still waited the full {@link
 * LeiosEbFollower#TARGETED_REPLY_TIMEOUT_NANOS} (10 s). A peer that offers a point and then never
 * answers {@code MsgLeiosBlockRequest} therefore still stalled every item queued behind it — the
 * {@code Votes} batch, and a reconnecting subscriber's seeded batch — for 10 s against a ~4 s vote
 * window. The budget was in place and the hole was still open.
 *
 * <p>The shape of the fix mirrors N-TXS exactly: when there IS a ladder to hand the remainder to
 * ({@code puller != null}), the standing link gets ONE window-sized attempt and the unfinished
 * point is escalated to the throwaway ladder, off this thread. A puller-less caller (deep catch-up
 * / loopback) has no ladder and no vote window, so it keeps the full per-reply deadline.
 */
final class Regression_l_body10s_standing_body_fetch_budget {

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
      out.add(new byte[] {(byte) i, (byte) tag, 0x5B});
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
   * <b>−</b> The peer sends a {@code BlockTxsOffer} and then goes silent on the <em>body</em>
   * request that the standing thread issues first. The {@code Votes} item right behind that offer
   * must still reach the store inside the vote window; before the fix it waited out the 10 s
   * targeted deadline, 2.5x the window — with the N-TXS closure budget already in place and never
   * reached.
   */
  @Test
  @Timeout(90)
  void aSilentBodyReplyMustNotHoldTheNextVotesItemPastTheVoteWindow() throws Exception {
    List<byte[]> bodies = txs(3, 0xB1);
    DemoLeiosFetch.Block eb = ebOver(bodies);
    DemoPoint point = new DemoPoint(1_881_001, eb.computeEbHash());

    LeiosRelayStore consumer = new LeiosRelayStore();
    CountDownLatch votesDeposited = new CountDownLatch(1);
    consumer.setVoteObserver(v -> votesDeposited.countDown());

    AtomicBoolean running = new AtomicBoolean(true);
    // The peer never answers the BODY request; released only at teardown so the responder thread
    // can exit. A controllable reply, not a sleep: the assertion is about WHEN the votes land
    // relative to a body reply that never comes.
    CountDownLatch releaseBodyReply = new CountDownLatch(1);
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
                      case DemoLeiosFetch.BlockRequest req ->
                          releaseBodyReply.await(); // the silent peer (#126 skip semantics)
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
                              new DemoLeiosNotify.Votes(List.of(vote(point, 7)))))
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
                          // standing body fetch is bounded by the vote window regardless of it.
                          LeiosEbFollower.TARGETED_REPLY_TIMEOUT_NANOS,
                          puller));

      boolean inWindow = votesDeposited.await(VOTE_WINDOW_MILLIS, TimeUnit.MILLISECONDS);
      long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000;
      assertTrue(
          inWindow,
          "the Votes item behind a silent BODY reply must be deposited inside the "
              + VOTE_WINDOW_MILLIS
              + "ms vote window; it took at least "
              + elapsedMillis
              + "ms (the 10s targeted deadline is 2.5x the window — the vote is worthless by"
              + " then)");
      assertFalse(consumer.hasTxs(point), "the silent peer served no body — nothing deposited");

      // The point is not dropped: a body the standing link could not get inside its budget is
      // handed to the throwaway ladder, exactly as an unfinished closure pull already is. Without
      // this the fix would trade vote latency for lost EBs.
      // Bounded by time, not by 200 polls: a loaded 2-vCPU runner may not schedule it in 5 s.
      long ladderDeadline = System.nanoTime() + 20_000_000_000L;
      while (ladderDials.get() == 0 && System.nanoTime() < ladderDeadline) {
        Thread.sleep(25);
      }
      assertTrue(
          ladderDials.get() > 0,
          "an EB body the standing link could not fetch in budget must escalate to the throwaway"
              + " ladder, not be dropped");
      follower.join(java.time.Duration.ofSeconds(30));
    } finally {
      running.set(false);
      releaseBodyReply.countDown();
    }
  }

  /**
   * <b>+</b> A bare {@code BlockOffer} whose body the peer serves at once is still stored on the
   * standing link — the budget bounds the slow case without changing the fast one.
   */
  @Test
  @Timeout(45)
  void anImmediatelyServedBodyOfferIsStillStored() throws Exception {
    List<byte[]> bodies = txs(4, 0xB2);
    DemoLeiosFetch.Block eb = ebOver(bodies);
    DemoPoint point = new DemoPoint(1_881_101, eb.computeEbHash());

    LeiosRelayStore consumer = new LeiosRelayStore();
    AtomicBoolean running = new AtomicBoolean(true);

    try (Muxes m = new Muxes();
        LeiosClosurePuller puller =
            new LeiosClosurePuller((pt, timeout) -> false, consumer, running::get)) {
      Thread.ofVirtual()
          .start(
              () -> {
                MuxChannel ch = m.server.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID);
                try {
                  while (running.get()) {
                    switch (DemoLeiosFetch.decode(ch.receiveItem())) {
                      case DemoLeiosFetch.BlockRequest req -> ch.send(eb.encode());
                      default -> {}
                    }
                  }
                } catch (RuntimeException done) {
                  // link torn down at test end
                }
              });
      Thread.ofVirtual()
          .start(
              () ->
                  new DemoLeiosNotifyServer(
                          m.server.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID),
                          scripted(new DemoLeiosNotify.BlockOffer(point, eb.totalTxBytes())))
                      .serve(running::get));

      Thread follower =
          Thread.ofVirtual()
              .start(
                  () ->
                      LeiosEbFollower.followInto(
                          m.client.channel(DemoLeiosNotify.MINI_PROTOCOL_ID),
                          m.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
                          consumer,
                          4,
                          LeiosEbFollower.TARGETED_REPLY_TIMEOUT_NANOS,
                          puller));
      follower.join(java.time.Duration.ofSeconds(30));
      assertTrue(
          consumer.block(point).isPresent(),
          "a promptly served EB body must still be stored on the standing link");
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
