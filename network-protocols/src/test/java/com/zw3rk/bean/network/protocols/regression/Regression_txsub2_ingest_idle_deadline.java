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
package com.zw3rk.bean.network.protocols.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxIngestActivity;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Message;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Server;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression: the tx-ingest wedge that blanked the mainnet producer's mempool for 50.5 h
 * (2026-08-05T18:11:26 → 2026-08-07T20:43:55), and a second session for 137 h.
 *
 * <p><b>What happened.</b> Every relay was healthy and ingesting 500–2300 txs/hour, but bean's
 * {@code tx.r} responder — the INGEST path, {@code TxSubmission2Server} — sat silent. relay-3's
 * session terminated as {@code tx.r r303/s301@199656514ms}: 55.46 h with no traffic, while
 * KeepAlive on the same bearer was healthy at {@code ka.r r19812/s19812@277ms}. Recovery never came
 * from bean; it came 55 h later when the <em>peer</em> reset the TCP connection, and the first
 * mempool {@code INSERT} in 50.5 h landed 12 s after that reset.
 *
 * <p><b>Where the thread was parked.</b> {@link #aParkedReceiveIsReleasedByAConnectionResetButA
 * ConsumerCallbackParkIsNot()} is the establishing evidence. Only a thread parked in {@code
 * MuxChannel.receive} is released by a peer TCP reset — {@code MuxChannel.closeChannel} is the sole
 * thing a reset can signal. A thread parked in the {@code consumer.receive(tx)} callback is not
 * released by it at all, so a callback park could not have produced the observed "connection reset,
 * then INSERT 12 s later" recovery. (Independently: every {@code MempoolTxConsumer} call is a
 * {@code synchronized} Mempool method doing only heap work, so it can park only by waiting for the
 * Mempool monitor — which is node-wide, would have frozen N2C submission and the forge too, and
 * would have been released the instant any other INSERT succeeded.) The park was the unbounded
 * {@code channel.receive(TxSubmission2::decode)} in {@code pull()}.
 *
 * <p><b>The bound.</b> TxSubmission2 legitimately blocks — see {@code
 * TxSubmission2Server.IdlePolicy} — so the fix is not a bare timeout. A reply the peer already owes
 * is bounded outright; the legitimately-blocking leg ends the session only on positive evidence
 * that the silence is anomalous (another peer is being fed right now), with an absolute backstop
 * that acts on one session at a time.
 */
final class Regression_txsub2_ingest_idle_deadline {

  private static final long MS = 1_000_000L;

  /** Bound the "peer already owes it" leg tightly; leave the blocking leg to the discriminator. */
  private static final TxSubmission2Server.IdlePolicy PEER_RELATIVE =
      new TxSubmission2Server.IdlePolicy(60_000 * MS, 300 * MS, 0L, 25 * MS);

  private final List<Link> links = new ArrayList<>();

  @AfterEach
  void tearDown() {
    for (Link link : links) {
      link.close();
    }
  }

  // -- the establishing evidence -------------------------------------------------------------

  @Test
  @Timeout(30)
  void aParkedReceiveIsReleasedByAConnectionResetButAConsumerCallbackParkIsNot() throws Exception {
    TxIngestActivity activity = new TxIngestActivity(System::nanoTime);

    // (a) parked awaiting the peer's reply — the site we believe the live threads were at.
    Link inReceive = link("in-receive", holdEverything(), activity, PEER_RELATIVE);
    inReceive.provider.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
    assertInstanceOf(
        TxSubmission2Message.RequestTxIds.class, inReceive.provider.receive(TxSubmission2::decode));
    // ...and now the peer says nothing, exactly as relay-3 did for 55.46 h.
    inReceive.serverMux.close(); // the peer resets the TCP connection
    inReceive.server.join(5_000);
    assertFalse(
        inReceive.server.isAlive(),
        "a receive park IS released by a connection reset — this is the only park site that can"
            + " produce the observed recovery 12 s after relay-3 reset the TCP connection");

    // (b) parked inside the consumer callback, which a reset cannot touch.
    CountDownLatch released = new CountDownLatch(1);
    CountDownLatch entered = new CountDownLatch(1);
    Link inCallback =
        link(
            "in-callback",
            new TxConsumer() {
              @Override
              public boolean hasTx(byte[] txId) {
                return false;
              }

              @Override
              public void receive(byte[] tx) {
                entered.countDown();
                try {
                  released.await();
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                }
              }
            },
            activity,
            PEER_RELATIVE);
    try {
      byte[] tx = tx(7);
      inCallback.provider.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
      assertInstanceOf(
          TxSubmission2Message.RequestTxIds.class,
          inCallback.provider.receive(TxSubmission2::decode));
      inCallback.provider.send(
          TxSubmission2.encode(new TxSubmission2Message.ReplyTxIds(List.of(idAndSize(tx)))));
      assertInstanceOf(
          TxSubmission2Message.RequestTxs.class, inCallback.provider.receive(TxSubmission2::decode));
      inCallback.provider.send(
          TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(tx))));
      assertTrue(entered.await(5, TimeUnit.SECONDS), "the responder reaches the owner callback");

      inCallback.serverMux.close(); // the same peer TCP reset
      inCallback.server.join(1_000);
      assertTrue(
          inCallback.server.isAlive(),
          "a consumer-callback park is NOT released by a connection reset, so it cannot explain the"
              + " incident's recovery — the live park was in receive(), not in the mempool");
    } finally {
      released.countDown();
    }
  }

  // -- the fix -------------------------------------------------------------------------------

  @Test
  @Timeout(60)
  void aDeadIngestSessionCollapsesItsBearerWhileAnotherPeerIsStillDelivering() throws Exception {
    TxIngestActivity activity = new TxIngestActivity(System::nanoTime);
    AtomicBoolean feeding = new AtomicBoolean(true);

    // The healthy peer: answers every request, as all three relays demonstrably were.
    Link healthy = link("healthy", holdEverything(), activity, PEER_RELATIVE);
    Thread feeder = feeder(healthy.provider, feeding);

    // The wedged peer: opens the protocol, answers the first request, then goes silent forever.
    // The owner's onDead action is a latch, which is what this test observes.
    java.util.concurrent.CountDownLatch awaitDead = new java.util.concurrent.CountDownLatch(1);
    Link wedged =
        link("wedged", holdEverything(), activity, PEER_RELATIVE, awaitDead::countDown);
    wedged.provider.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
    assertInstanceOf(
        TxSubmission2Message.RequestTxIds.class, wedged.provider.receive(TxSubmission2::decode));
    wedged.provider.send(
        TxSubmission2.encode(new TxSubmission2Message.ReplyTxIds(List.of(idAndSize(tx(1))))));
    assertInstanceOf(
        TxSubmission2Message.RequestTxs.class, wedged.provider.receive(TxSubmission2::decode));
    wedged.provider.send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(tx(1)))));
    assertInstanceOf(
        TxSubmission2Message.RequestTxIds.class, wedged.provider.receive(TxSubmission2::decode));

    try {
      // The verdict is delivered to the BEARER OWNER, not taken by this responder
      // (BEAN-ADR-20260817-01). What must happen is that the dead session is judged dead and the
      // owner's action runs; whether the bearer then collapses is the owner's decision, because the
      // same mux carries ChainSync/BlockFetch — on an outbound link, our own block egress — and this
      // responder cannot know the connection's role.
      //
      // Do NOT assert on serverMux.isClosed() here. This harness runs the bearer over
      // PipedInputStream, whose read end dies with the writing thread, so a responder simply
      // RETURNING makes its mux look collapsed — the assertion would pass against production code
      // that no longer closes anything, and would keep passing if onDead were deleted. The invoked
      // callback is the harness-independent observable.
      assertTrue(
          awaitDead.await(20, java.util.concurrent.TimeUnit.SECONDS),
          "a session that goes silent while another peer keeps delivering must be judged dead and"
              + " reported to the bearer owner — instead of waiting 55 h for the peer to reset the"
              + " TCP");
      assertFalse(
          healthy.serverMux.isClosed(), "the peer that is actually delivering is left alone");
    } finally {
      feeding.set(false);
      feeder.join(5_000);
    }
  }

  @Test
  @Timeout(60)
  void aQuietNetworkNeverCollapsesAnIngestSession() throws Exception {
    // The guard on the fix. A blocking RequestTxIds against a peer with an empty mempool waits
    // indefinitely BY DESIGN (ouroboros-network gives that state waitForever). Two peers that both
    // legitimately have nothing must both stay connected however long they say nothing — a bare
    // elapsed-time deadline here would disconnect healthy relays on a quiet network, and on a
    // producer each collapse is a hole in the path a forged block diffuses out on.
    TxIngestActivity activity = new TxIngestActivity(System::nanoTime);

    Link a = link("quiet-a", holdEverything(), activity, PEER_RELATIVE);
    a.provider.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
    assertInstanceOf(
        TxSubmission2Message.RequestTxIds.class, a.provider.receive(TxSubmission2::decode));

    Thread.sleep(200); // open the second connection at a visibly different instant
    Link b = link("quiet-b", holdEverything(), activity, PEER_RELATIVE);
    b.provider.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
    assertInstanceOf(
        TxSubmission2Message.RequestTxIds.class, b.provider.receive(TxSubmission2::decode));

    // Both peers now hold their blocking replies open — correctly — for many multiples of the
    // peer-relative deadline (300 ms).
    Thread.sleep(3_000);

    assertFalse(a.serverMux.isClosed(), "a quiet peer must not be disconnected");
    assertFalse(b.serverMux.isClosed(), "…nor the peer that merely connected at a different time");
    assertTrue(a.server.isAlive());
    assertTrue(b.server.isAlive());
  }

  @Test
  @Timeout(60)
  void aPeerThatAdvertisesTxIdsThenWithholdsTheBodiesIsBounded() throws Exception {
    // The other unbounded receive. Once the peer has advertised txids it HOLDS those transactions,
    // so the reply is owed now; upstream bounds this state too (ProtocolTimeLimits: shortWait).
    // No discriminator is needed or wanted — this one is a peer fault outright.
    TxIngestActivity activity = new TxIngestActivity(System::nanoTime);
    TxSubmission2Server.IdlePolicy shortResponse =
        new TxSubmission2Server.IdlePolicy(300 * MS, 0L, 0L, 25 * MS);

    Link link = link("withholds-bodies", holdEverything(), activity, shortResponse);
    link.provider.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
    assertInstanceOf(
        TxSubmission2Message.RequestTxIds.class, link.provider.receive(TxSubmission2::decode));
    link.provider.send(
        TxSubmission2.encode(new TxSubmission2Message.ReplyTxIds(List.of(idAndSize(tx(3))))));
    assertInstanceOf(
        TxSubmission2Message.RequestTxs.class, link.provider.receive(TxSubmission2::decode));
    // ...and the bodies never come.

    assertTrue(
        awaitClosed(link.serverMux, 20_000),
        "a peer that advertises txids and then withholds the bodies must not park us forever");
  }

  @Test
  @Timeout(60)
  void theAbsoluteBackstopRecoversASessionEvenWhenEveryPeerIsSilent() throws Exception {
    // The peer-relative rule cannot see anything when every session is silent at once (or when only
    // one peer is configured). The absolute backstop is the last resort for that case; it acts on
    // the idlest session only, so peers are recovered one at a time.
    //
    // Two mechanics here were changed deliberately by BEAN-ADR-20260817-01/-02 and are pinned as
    // such. (-02) The peer must have answered at least ONCE to be convictable: a session that never
    // spoke is unused, not wedged — a bean relay accepting our dial never sends MsgInit at all —
    // so the wedge is set up as "fed, then silent", the relay-3 shape. (-01) The verdict ends the
    // RESPONDER and notifies the bearer's owner; it no longer closes the mux itself, because the
    // same mux carries ChainSync/BlockFetch (on an outbound link, our own block egress).
    TxIngestActivity activity = new TxIngestActivity(System::nanoTime);
    TxSubmission2Server.IdlePolicy shortHard =
        new TxSubmission2Server.IdlePolicy(60_000 * MS, 0L, 500 * MS, 25 * MS);

    AtomicBoolean ownerAsked = new AtomicBoolean();
    Link only = fedThenSilent("alone", activity, shortHard, () -> ownerAsked.set(true));

    only.server.join(20_000);
    assertFalse(
        only.server.isAlive(),
        "even with no peer to compare against, ingest silence must eventually end the session"
            + " rather than persist for 55 hours");
    assertTrue(
        ownerAsked.get(),
        "…and the bearer's owner is told, so a producer that wants the peer to redial still can");
    assertTrue(activity.samples().isEmpty(), "…and the dead session leaves the gauge");
  }

  @Test
  @Timeout(60)
  void theAbsoluteBackstopStaggersItsConvictionsInsteadOfCascadingAcrossEveryBearer()
      throws Exception {
    // BEAN-ADR-20260817-03. Both peers were fed and then went silent together — an ordinary
    // transaction-free stretch, routine on preview, preprod and Musashi. Pre-fix the two ended
    // within one poll slice of each other (25 ms here; 30 s in production) rather than one hard
    // window apart, because run()'s try-with-resources deregisters the convicted session BEFORE the
    // verdict is handled, which promotes the next-idlest immediately. Exempting never-fed sessions
    // (-02) does not help: every session here has answered.
    TxIngestActivity activity = new TxIngestActivity(System::nanoTime);
    TxSubmission2Server.IdlePolicy shortHard =
        new TxSubmission2Server.IdlePolicy(60_000 * MS, 0L, 600 * MS, 25 * MS);

    Link first = fedThenSilent("stagger-a", activity, shortHard, () -> {});
    Link second = fedThenSilent("stagger-b", activity, shortHard, () -> {});

    long firstEnded = awaitEnded(first.server, 20_000);
    assertTrue(firstEnded > 0, "the idlest session is still recovered at the deadline");
    long secondEnded = awaitEnded(second.server, 20_000);
    assertTrue(secondEnded > 0, "and the next one eventually is too — rate-limited, not disabled");

    long gapMillis = (secondEnded - firstEnded) / MS;
    assertTrue(
        gapMillis >= 400,
        "the second bearer must survive a full backstop window after the first, not fall within a"
            + " poll slice of it; the gap was "
            + gapMillis
            + " ms");
  }

  @Test
  @Timeout(60)
  void aPeerAnsweringEveryBlockingRequestWithAnEmptyListIsNotTreatedAsLiveIngest() throws Exception {
    // BEAN-ADR-20260817-04, the NEGATIVE case. Pre-fix this was the way to reach the incident's
    // outcome THROUGH the fix: any answer refreshed the session's liveness clock, so a peer that
    // replied ReplyTxIds([]) to every blocking request kept idleNanos near zero, was never
    // convicted, delivered zero transactions, and span one round-trip per iteration with no
    // backoff. The idle policy here cannot convict anyone (both idle bounds disabled), so the only
    // thing that can end this session is the reply check itself.
    TxIngestActivity activity = new TxIngestActivity(System::nanoTime);
    TxSubmission2Server.IdlePolicy neverConvicts =
        new TxSubmission2Server.IdlePolicy(60_000 * MS, 0L, 0L, 25 * MS);

    Link link = link("empty-spinner", holdEverything(), activity, neverConvicts);
    link.provider.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
    assertInstanceOf(
        TxSubmission2Message.RequestTxIds.class, link.provider.receive(TxSubmission2::decode));

    link.provider.send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxIds(List.of())));

    assertThrows(
        MuxException.class,
        () -> link.provider.receive(TxSubmission2::decode, 2_000 * MS),
        "an empty answer to a blocking request must not earn another request — that free spin is"
            + " what let a peer hold the session at zero ingest indefinitely");
    link.server.join(5_000);
    assertFalse(
        link.server.isAlive(),
        "…and the session ends as the peer fault it is, instead of looping forever");
  }

  @Test
  @Timeout(60)
  void aNonEmptyReplyIsStillAcceptedAndCountsAsIngestLiveness() throws Exception {
    // BEAN-ADR-20260817-04, the POSITIVE case: ordinary ingest — the whole point of the responder —
    // is untouched. The peer offers one txid, we fetch the body, the offer is counted on the gauge,
    // and the next round begins.
    TxIngestActivity activity = new TxIngestActivity(System::nanoTime);
    TxSubmission2Server.IdlePolicy neverConvicts =
        new TxSubmission2Server.IdlePolicy(60_000 * MS, 0L, 0L, 25 * MS);

    Link link = link("in/20.0.0.11:3000", holdEverything(), activity, neverConvicts);
    link.provider.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
    assertInstanceOf(
        TxSubmission2Message.RequestTxIds.class, link.provider.receive(TxSubmission2::decode));
    link.provider.send(
        TxSubmission2.encode(new TxSubmission2Message.ReplyTxIds(List.of(idAndSize(tx(1))))));
    assertInstanceOf(
        TxSubmission2Message.RequestTxs.class,
        link.provider.receive(TxSubmission2::decode),
        "the offer is accepted and the body requested");
    link.provider.send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(tx(1)))));
    assertInstanceOf(
        TxSubmission2Message.RequestTxIds.class,
        link.provider.receive(TxSubmission2::decode),
        "…and the next round is requested, so ingest continues");

    TxIngestActivity.Sample sample = activity.samples().get(0);
    assertEquals(1L, sample.offers(), "the non-empty offer counts as liveness");
    assertEquals(1L, sample.txIds());
    assertTrue(link.server.isAlive());
  }

  @Test
  @Timeout(60)
  void theIdleAgeOfEachIngestSessionIsObservableBeforeItBecomesAWedge() throws Exception {
    // The early warning the RCA asked for: the wedge signature (one connection's idle age climbing
    // without bound while another's stays near zero) must be readable from a live node.
    TxIngestActivity activity = new TxIngestActivity(System::nanoTime);
    AtomicBoolean feeding = new AtomicBoolean(true);

    Link healthy = link("in/20.0.0.11:3000", holdEverything(), activity, PEER_RELATIVE);
    Thread feeder = feeder(healthy.provider, feeding);

    // A peer that never answers at all: its idle age is what an operator would have alerted on.
    TxSubmission2Server.IdlePolicy neverCollapse =
        new TxSubmission2Server.IdlePolicy(60_000 * MS, 0L, 0L, 25 * MS);
    Link silent = link("in/20.0.0.12:3000", holdEverything(), activity, neverCollapse);
    silent.provider.send(TxSubmission2.encode(new TxSubmission2Message.Init()));

    try {
      Thread.sleep(1_500);

      List<TxIngestActivity.Sample> samples = activity.samples();
      TxIngestActivity.Sample worst = samples.get(0); // most idle first
      assertTrue(
          worst.peer().equals("in/20.0.0.12:3000"),
          "the wedged connection is the one surfaced first, by name: " + activity.describe());
      assertTrue(
          worst.idleMillis() >= 1_000,
          "its idle age is reported and climbing: " + activity.describe());
      assertTrue(worst.offers() == 0, "…with no offer ever answered on it");

      TxIngestActivity.Sample fed =
          samples.stream().filter(s -> s.peer().equals("in/20.0.0.11:3000")).findFirst().orElseThrow();
      assertTrue(fed.offers() > 0, "the healthy connection is visibly being fed");
      assertTrue(
          fed.idleMillis() < worst.idleMillis(),
          "and its idle age stays low, which is what makes the wedge stand out");
    } finally {
      feeding.set(false);
      feeder.join(5_000);
    }
  }

  // -- harness -------------------------------------------------------------------------------

  /** A consumer that admits nothing and never blocks — the ingest sink is not what is under test. */
  private static TxConsumer holdEverything() {
    List<byte[]> sink = new CopyOnWriteArrayList<>();
    return new TxConsumer() {
      @Override
      public boolean hasTx(byte[] txId) {
        return false;
      }

      @Override
      public void receive(byte[] tx) {
        sink.add(tx);
      }
    };
  }

  /** A peer that answers every RequestTxIds promptly, i.e. a demonstrably live tx-ingest session. */
  private static Thread feeder(MuxChannel provider, AtomicBoolean running) {
    return Thread.ofVirtual()
        .start(
            () -> {
              try {
                provider.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
                int n = 0;
                while (running.get()) {
                  provider.receive(TxSubmission2::decode); // RequestTxIds
                  provider.send(
                      TxSubmission2.encode(
                          new TxSubmission2Message.ReplyTxIds(List.of(idAndSize(tx(++n))))));
                  provider.receive(TxSubmission2::decode); // RequestTxs
                  provider.send(
                      TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(tx(n)))));
                  Thread.sleep(20);
                }
              } catch (RuntimeException | InterruptedException ended) {
                // the test finished and closed the bearer
              }
            });
  }

  private static boolean awaitClosed(Mux mux, long millis) throws InterruptedException {
    long deadline = System.nanoTime() + millis * MS;
    while (System.nanoTime() < deadline) {
      if (mux.isClosed()) {
        return true;
      }
      Thread.sleep(25);
    }
    return false;
  }

  private record Link(Mux clientMux, Mux serverMux, MuxChannel provider, Thread server) {
    void close() {
      clientMux.close();
      serverMux.close();
    }
  }

  /**
   * A link whose peer opens the protocol, answers exactly one request, and then goes silent — the
   * relay-3 shape ({@code tx.r r303/s301}: fed, then 55.46 h of nothing), and since
   * BEAN-ADR-20260817-02 the only shape the death verdict may convict. {@code onDead} is the
   * bearer owner's opt-in action (BEAN-ADR-20260817-01).
   */
  private Link fedThenSilent(
      String peer,
      TxIngestActivity activity,
      TxSubmission2Server.IdlePolicy policy,
      Runnable onDead)
      throws IOException {
    Link link = link(peer, holdEverything(), activity, policy, onDead);
    link.provider.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
    assertInstanceOf(
        TxSubmission2Message.RequestTxIds.class, link.provider.receive(TxSubmission2::decode));
    link.provider.send(
        TxSubmission2.encode(new TxSubmission2Message.ReplyTxIds(List.of(idAndSize(tx(1))))));
    assertInstanceOf(
        TxSubmission2Message.RequestTxs.class, link.provider.receive(TxSubmission2::decode));
    link.provider.send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(tx(1)))));
    assertInstanceOf(
        TxSubmission2Message.RequestTxIds.class, link.provider.receive(TxSubmission2::decode));
    return link;
  }

  /** Wait for a responder to end, returning the {@code nanoTime} it was seen ended, else -1. */
  private static long awaitEnded(Thread responder, long millis) throws InterruptedException {
    responder.join(millis);
    return responder.isAlive() ? -1L : System.nanoTime();
  }

  private Link link(
      String peer, TxConsumer consumer, TxIngestActivity activity, TxSubmission2Server.IdlePolicy p)
      throws IOException {
    return link(peer, consumer, activity, p, () -> {});
  }

  private Link link(
      String peer,
      TxConsumer consumer,
      TxIngestActivity activity,
      TxSubmission2Server.IdlePolicy p,
      Runnable onDead)
      throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    Mux clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    Mux serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    Thread server =
        Thread.ofVirtual()
            .name("serve-txsub-" + peer)
            .start(
                new TxSubmission2Server(
                        serverMux.responderChannel(MiniProtocolId.TX_SUBMISSION2),
                        consumer,
                        peer,
                        ProtocolViolationLog.shared(),
                        activity,
                        p,
                        onDead)
                    ::run);
    Link link =
        new Link(clientMux, serverMux, clientMux.channel(MiniProtocolId.TX_SUBMISSION2), server);
    links.add(link);
    return link;
  }

  private static byte[] tx(int n) {
    byte[] body = new CborWriter().writeMapHeader(1).writeUInt(0).writeUInt(n).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeMapHeader(0)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static TxSubmission2Message.TxIdAndSize idAndSize(byte[] tx) {
    CborReader reader = new CborReader(MemorySegment.ofArray(tx));
    reader.readArrayHeader();
    byte[] txId = Blake2b.hash256(reader.readRawItem().toArray(ValueLayout.JAVA_BYTE));
    return new TxSubmission2Message.TxIdAndSize(txId, TxSubmission2.txWireSize(tx.length));
  }
}
