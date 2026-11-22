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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@link LeiosFetchLinks}: a closure a peer OFFERED is pulled over that peer's long-lived intake
 * link (past upstream's 887 s stranger lock), everything else and every shortfall dials fresh, one
 * pull at a time per link, never holding up the link's notify stream, and the override restores the
 * fresh dial for every pull.
 */
final class LeiosFetchLinksTest {

  private static final LeiosClosureSource SRC = new LeiosClosureSource("peer.example", 3001, 164);
  private static final long TIMEOUT_NANOS = 2_000_000_000L;
  private static final long AGED_NANOS = 1_000L * 1_000_000_000L; // a link 1000 s old

  private final List<AutoCloseable> closeables = new ArrayList<>();
  private final List<String> timerLines = new CopyOnWriteArrayList<>();

  @AfterEach
  void tearDown() throws Exception {
    ClosurePullTimers.install(null);
    for (AutoCloseable c : closeables) {
      c.close();
    }
  }

  // ---------------------------------------------------------------------------------------------
  // (+) the reuse path
  // ---------------------------------------------------------------------------------------------

  @Test
  @Timeout(30)
  @DisplayName("(+) a peer that offered the closure is pulled over its link; no fresh dial")
  void offeredClosureUsesTheLink() throws Exception {
    ClosurePullTimers.install(new ClosurePullTimers(timerLines::add, () -> 0L, Long.MAX_VALUE));
    Fixture fx = fixture(3, 1);
    Peer peer = peer(fx.serving, null);
    LeiosFetchLinks links = new LeiosFetchLinks();
    links.register(SRC, peer.clientFetch(), System.nanoTime() - AGED_NANOS);
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(fx.point, SRC);
    CountingFresh fresh = new CountingFresh(ClosureFetchOutcome.CONNECT_FAILED);
    LeiosRelayStore local = new LeiosRelayStore();

    ClosurePullTimers.Pull pull =
        ClosurePullTimers.begin(ClosurePullTimers.PATH_DIRECTED, -1, SRC, fx.point);
    ClosureFetchOutcome outcome =
        ClosurePullTimers.within(
            pull,
            () ->
                links.fetch(SRC, fx.point, local, TIMEOUT_NANOS, c -> {}, W36, null, book, fresh));
    ClosurePullTimers.finish(pull, outcome);

    assertEquals(ClosureFetchOutcome.SERVED, outcome);
    assertTrue(
        local.hasTxs(fx.point), "the closure is deposited, hash-verified, as on a fresh dial");
    assertEquals(0, fresh.calls.get(), "no throwaway connection");
    assertTrue(peer.txRequests.get() > 0, "the requests went over the link");
    String line = timerLines.getFirst();
    assertTrue(line.contains(" conn=LINK ") && line.contains(" locked=no "), line);
    assertTrue(links.status().contains("pulls=1 held=1"), links.status());
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) the follower's fetcher routes through the links when they are armed")
  void followerFetcherUsesLinks() throws Exception {
    Fixture fx = fixture(2, 2);
    Peer peer = peer(fx.serving, null);
    LeiosFetchLinks links = new LeiosFetchLinks();
    // The source names a dead port: only the link can serve it.
    LeiosClosureSource dead = new LeiosClosureSource("127.0.0.1", deadPort(), 164);
    links.register(dead, peer.clientFetch(), System.nanoTime() - AGED_NANOS);
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(fx.point, dead);
    LeiosRelayStore local = new LeiosRelayStore();

    LeiosClosureSources.RacingSourceFetcher armed =
        LeiosEbFollower.closureFetcher(
            local,
            W36,
            null,
            new LeiosEbFollower.OfferGraph(book, LeiosVoteDedupGate.DISABLED, links));
    assertEquals(ClosureFetchOutcome.SERVED, armed.fetch(dead, fx.point, TIMEOUT_NANOS, c -> {}));

    // The override (no links): the same offered closure, the same source, goes fresh — and fails.
    Fixture other = fixture(2, 3);
    book.recordClosure(other.point, dead);
    LeiosClosureSources.RacingSourceFetcher unarmed =
        LeiosEbFollower.closureFetcher(
            local, W36, null, new LeiosEbFollower.OfferGraph(book, LeiosVoteDedupGate.DISABLED));
    assertEquals(
        ClosureFetchOutcome.CONNECT_FAILED,
        unarmed.fetch(dead, other.point, TIMEOUT_NANOS, c -> {}),
        "without links every pull is the fresh dial, exactly as before");
  }

  // ---------------------------------------------------------------------------------------------
  // (-) when the link is NOT used
  // ---------------------------------------------------------------------------------------------

  @Test
  @Timeout(30)
  @DisplayName("(-) a body-only offer, or no offer, never touches the link: fresh dial")
  void unofferedClosureDialsFresh() throws Exception {
    Fixture fx = fixture(2, 4);
    Peer peer = peer(fx.serving, null);
    LeiosFetchLinks links = new LeiosFetchLinks();
    links.register(SRC, peer.clientFetch(), System.nanoTime() - AGED_NANOS);
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordBody(fx.point, SRC); // body only: the closure may still be assembling upstream
    CountingFresh fresh = new CountingFresh(ClosureFetchOutcome.SERVED);
    LeiosRelayStore local = new LeiosRelayStore();

    assertEquals(
        ClosureFetchOutcome.SERVED,
        links.fetch(SRC, fx.point, local, TIMEOUT_NANOS, c -> {}, W36, null, book, fresh));
    assertEquals(
        ClosureFetchOutcome.SERVED,
        links.fetch(SRC, fx.point, local, TIMEOUT_NANOS, c -> {}, W36, null, null, fresh));
    assertEquals(2, fresh.calls.get());
    assertEquals(0, peer.bodyRequests.get() + peer.txRequests.get(), "nothing went over the link");
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) a busy link is not waited for: the second pull dials fresh")
  void busyLinkDialsFresh() throws Exception {
    Fixture fx = fixture(2, 5);
    Peer peer = peer(fx.serving, null);
    LeiosFetchLinks links = new LeiosFetchLinks();
    links.register(SRC, peer.clientFetch(), System.nanoTime() - AGED_NANOS);
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(fx.point, SRC);
    assertNotNull(links.tryBorrow(SRC), "the first borrower holds it");
    CountingFresh fresh = new CountingFresh(ClosureFetchOutcome.SERVED);

    links.fetch(
        SRC, fx.point, new LeiosRelayStore(), TIMEOUT_NANOS, c -> {}, W36, null, book, fresh);

    assertEquals(1, fresh.calls.get(), "one pull per link: the rest go fresh, never queue");
    assertEquals(0, peer.txRequests.get());
    assertTrue(links.status().contains("busy=1"), links.status());
  }

  // ---------------------------------------------------------------------------------------------
  // fallback, out-of-step, heal
  // ---------------------------------------------------------------------------------------------

  @Test
  @Timeout(30)
  @DisplayName(
      "(-) a link reply timeout falls back to a fresh dial; the link owes one reply, then pairs")
  void timeoutFallsBackThenHeals() throws Exception {
    Fixture slow = fixture(2, 6);
    Fixture next = fixture(2, 7);
    Fixture later = fixture(2, 8);
    LeiosRelayStore serving = new LeiosRelayStore();
    for (Fixture f : List.of(slow, next, later)) {
      serving.putEb(f.point, f.eb);
      serving.putTxs(f.point, f.txs);
    }
    CountDownLatch release = new CountDownLatch(1);
    Peer peer = peer(serving, p -> p.equals(slow.point) ? release : null);
    LeiosFetchLinks links = new LeiosFetchLinks();
    links.register(SRC, peer.clientFetch(), System.nanoTime() - AGED_NANOS);
    LeiosOfferBook book = new LeiosOfferBook();
    for (Fixture f : List.of(slow, next, later)) {
      book.recordClosure(f.point, SRC);
    }
    CountingFresh fresh = new CountingFresh(ClosureFetchOutcome.SERVED);
    LeiosRelayStore local = new LeiosRelayStore();
    local.putEb(slow.point, slow.eb); // body held: the stalled request is the tx request

    ClosurePullTimers.install(new ClosurePullTimers(timerLines::add, () -> 0L, Long.MAX_VALUE));
    ClosurePullTimers.Pull pull =
        ClosurePullTimers.begin(ClosurePullTimers.PATH_RACE, 0, SRC, slow.point);
    ClosureFetchOutcome first =
        ClosurePullTimers.within(
            pull,
            () ->
                links.fetch(SRC, slow.point, local, 200_000_000L, c -> {}, W36, null, book, fresh));
    ClosurePullTimers.finish(pull, first);
    assertEquals(ClosureFetchOutcome.SERVED, first, "the fresh dial took over at once");
    assertEquals(1, fresh.calls.get());
    assertTrue(timerLines.getFirst().endsWith(" fallback=LINK"), timerLines.getFirst());
    assertEquals(1, links.linkFor(SRC).owed(), "one request went unanswered");

    links.fetch(SRC, next.point, local, TIMEOUT_NANOS, c -> {}, W36, null, book, fresh);
    assertEquals(2, fresh.calls.get(), "a link that owes a reply is not lent");
    assertEquals(1, peer.txRequests.get() + peer.bodyRequests.get(), "nothing more was sent");

    release.countDown(); // the late reply for `slow` now arrives on the link
    peer.awaitTxReplies(1);
    await(() -> links.lendable(SRC), "the late reply was read off the link");

    ClosureFetchOutcome healed =
        links.fetch(SRC, later.point, local, TIMEOUT_NANOS, c -> {}, W36, null, book, fresh);
    assertEquals(ClosureFetchOutcome.SERVED, healed, "the late reply was drained, not mispaired");
    assertEquals(2, fresh.calls.get(), "served over the healed link");
    assertTrue(local.hasTxs(later.point));
    assertEquals(0, links.linkFor(SRC).owed());
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) a race lost elsewhere stops the link pull: no fallback, link stays in step")
  void cancelledPullStopsCleanly() throws Exception {
    Fixture fx = fixture(2, 9);
    Peer peer = peer(fx.serving, null);
    LeiosFetchLinks links = new LeiosFetchLinks();
    links.register(SRC, peer.clientFetch(), System.nanoTime() - AGED_NANOS);
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(fx.point, SRC);
    CountingFresh fresh = new CountingFresh(ClosureFetchOutcome.SERVED);
    LeiosRelayStore local = new LeiosRelayStore();
    local.putEb(fx.point, fx.eb);

    ClosureFetchOutcome outcome =
        links.fetch(
            SRC,
            fx.point,
            local,
            TIMEOUT_NANOS,
            handle -> closeQuietly(handle), // the racer cancels before the first request
            W36,
            null,
            book,
            fresh);

    assertEquals(ClosureFetchOutcome.CLOSURE_INCOMPLETE, outcome);
    assertEquals(0, fresh.calls.get(), "a cancelled attempt does not dial fresh");
    assertEquals(0, peer.txRequests.get(), "stopped before any request went out");
    assertEquals(0, links.linkFor(SRC).owed());
    assertFalse(peer.client.isClosed(), "cancelling never closes the intake connection");
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) a body that fails its check ends the intake connection (WS81), then fresh")
  void bodyCheckFailureEndsTheConnection() throws Exception {
    Fixture fx = fixture(2, 10);
    Peer peer = peer(fx.serving, null);
    LeiosFetchLinks links = new LeiosFetchLinks();
    links.register(SRC, peer.clientFetch(), System.nanoTime() - AGED_NANOS);
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(fx.point, SRC);
    CountingFresh fresh = new CountingFresh(ClosureFetchOutcome.SERVED);
    var previous =
        LeiosEbFollower.useFetchReplyDecoderForTest(
            bytes -> {
              throw new IllegalStateException("corrupt body");
            });
    try {
      links.fetch(
          SRC, fx.point, new LeiosRelayStore(), TIMEOUT_NANOS, c -> {}, W36, null, book, fresh);
    } finally {
      LeiosEbFollower.useFetchReplyDecoderForTest(previous);
    }
    assertTrue(peer.client.isClosed(), "the peer's bad body cost it the connection");
    assertEquals(1, fresh.calls.get(), "and the pull still got its fresh dial");
    assertNull(links.tryBorrow(SRC), "a closed link is never lent again");
  }

  // ---------------------------------------------------------------------------------------------
  // no head-of-line blocking
  // ---------------------------------------------------------------------------------------------

  @Test
  @Timeout(30)
  @DisplayName("(+) a stalled link pull does not hold up the same connection's notify stream")
  void notifyFlowsWhileALinkPullIsStalled() throws Exception {
    Fixture fx = fixture(2, 11);
    CountDownLatch release = new CountDownLatch(1);
    LeiosRelayStore notifying = new LeiosRelayStore();
    DemoLeiosNotify.Vote vote = new DemoLeiosNotify.Vote(new byte[32], 3, flaggedSig());
    Peer peer = peer(fx.serving, p -> release, notifying);
    LeiosFetchLinks links = new LeiosFetchLinks();
    links.register(SRC, peer.clientFetch(), System.nanoTime() - AGED_NANOS);
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(fx.point, SRC);
    LeiosRelayStore local = new LeiosRelayStore();
    local.putEb(fx.point, fx.eb);

    CompletableFuture<ClosureFetchOutcome> pulling =
        CompletableFuture.supplyAsync(
            () ->
                links.fetch(
                    SRC,
                    fx.point,
                    local,
                    10_000_000_000L,
                    c -> {},
                    W36,
                    null,
                    book,
                    new CountingFresh(ClosureFetchOutcome.FETCH_FAILED)),
            task -> Thread.ofVirtual().start(task)); // not the 1-worker common pool of 2 vCPUs
    peer.awaitTxRequests(1); // the link pull is now parked on its reply
    notifying.putVotes(List.of(vote));

    long t0 = System.nanoTime();
    LeiosOfferIntake.Stats heard =
        LeiosOfferIntake.drain(
            peer.client.channel(DemoLeiosNotify.MINI_PROTOCOL_ID),
            SRC,
            new LeiosRelayStore(),
            book,
            LeiosVoteDedupGate.DISABLED,
            1,
            null);
    long notifyMillis = (System.nanoTime() - t0) / 1_000_000L;

    assertEquals(1, heard.votesAdmitted(), "the vote crossed the same connection");
    assertFalse(pulling.isDone(), "...while the closure pull was still waiting");
    assertTrue(notifyMillis < 2_000, "notify was not queued behind the pull: " + notifyMillis);
    release.countDown();
    assertEquals(ClosureFetchOutcome.SERVED, pulling.get(10, TimeUnit.SECONDS));
  }

  // ---------------------------------------------------------------------------------------------
  // the intake registers its connection; the override
  // ---------------------------------------------------------------------------------------------

  @Test
  @Timeout(30)
  @DisplayName("(+) an intake connection registers its link for its life and removes it after")
  void intakeRegistersItsLink() throws Exception {
    LeiosRelayStore notifying = new LeiosRelayStore();
    try (HandshakingUpstream up = new HandshakingUpstream(notifying)) {
      LeiosClosureSource source = new LeiosClosureSource("127.0.0.1", up.port(), 164);
      LeiosFetchLinks links = new LeiosFetchLinks();
      AtomicBoolean running = new AtomicBoolean(true);
      Thread intake =
          Thread.ofVirtual()
              .start(
                  () ->
                      LeiosOfferIntake.run(
                          source,
                          new LeiosRelayStore(),
                          new LeiosOfferBook(),
                          LeiosVoteDedupGate.DISABLED,
                          running::get,
                          new LeiosOfferIntake.Tuning(60_000, 60_000),
                          LeiosVoteTrace.Hop.OFF,
                          W36,
                          links));
      await(() -> links.linkFor(source) != null, "the connection's link is registered");
      LeiosFetchLinks.Link link = links.linkFor(source);
      assertTrue(link.ageMillis(System.nanoTime()) >= 0);
      running.set(false);
      up.dropConnections(); // the intake's connection ends
      await(() -> links.linkFor(source) == null, "the ended connection's link is gone");
      intake.interrupt();
    }
  }

  @Test
  @DisplayName("(+) the override: reuseLinks=false (any case) turns reuse off; anything else on")
  void overrideProperty() {
    assertTrue(LeiosFetchLinks.reuseEnabled(null), "default on");
    assertTrue(LeiosFetchLinks.reuseEnabled("true"));
    assertTrue(LeiosFetchLinks.reuseEnabled("junk"), "a typo never turns reuse off");
    assertFalse(LeiosFetchLinks.reuseEnabled("false"));
    assertFalse(LeiosFetchLinks.reuseEnabled(" FALSE "));
  }

  // ---------------------------------------------------------------------------------------------
  // Staying in step by count (review M1, L3), on the W42 tag pin
  // ---------------------------------------------------------------------------------------------

  private static final java.util.function.LongUnaryOperator NO_BOUND = slot -> 1L << 30;

  @Test
  @Timeout(30)
  @DisplayName("(+) W42 tag pin: a reply later than any rest is read off, then the link pairs")
  void w42LateReplyIsReadOffThenTheLinkPairs() throws Exception {
    Fixture slow = fixture(2, 20);
    Fixture later = fixture(2, 21);
    LeiosRelayStore serving = new LeiosRelayStore();
    for (Fixture f : List.of(slow, later)) {
      serving.putEb(f.point, f.eb);
      serving.putTxs(f.point, f.txs);
    }
    CountDownLatch release = new CountDownLatch(1);
    Peer peer = peer(serving, p -> p.equals(slow.point) ? release : null, null, W42);
    LeiosFetchLinks links = new LeiosFetchLinks();
    links.register(SRC, peer.clientFetch(), System.nanoTime() - AGED_NANOS);
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(slow.point, SRC);
    book.recordClosure(later.point, SRC);
    LeiosRelayStore local = new LeiosRelayStore();
    local.putEb(slow.point, slow.eb);
    local.putEb(later.point, later.eb);
    CountingFresh fresh = new CountingFresh(ClosureFetchOutcome.CONNECT_FAILED);

    links.fetch(SRC, slow.point, local, 200_000_000L, c -> {}, W42, NO_BOUND, book, fresh);
    assertEquals(1, links.linkFor(SRC).owed());
    Thread.sleep(300); // longer than the old 50 ms-style heal: time alone must not lend it
    assertFalse(links.lendable(SRC), "still owed: not lent, however long it rested");

    release.countDown();
    await(() -> links.lendable(SRC), "the late reply was read off the link");
    ClosureFetchOutcome outcome =
        links.fetch(SRC, later.point, local, TIMEOUT_NANOS, c -> {}, W42, NO_BOUND, book, fresh);

    assertEquals(ClosureFetchOutcome.SERVED, outcome, "the W42 reply paired with its request");
    assertTrue(local.hasTxs(later.point));
    assertFalse(peer.client.isClosed(), "an honest peer keeps its intake connection");
    assertEquals(1, fresh.calls.get(), "only the timed-out pull fell back");
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) a reply owed past the bound marks the link overdue; it re-arms when it arrives")
  void owedPastTheBoundReArmsWhenTheReplyArrives() throws Exception {
    Fixture slow = fixture(2, 22);
    CountDownLatch release = new CountDownLatch(1);
    Peer peer = peer(slow.serving, p -> release, null, W42);
    AtomicLong clock = new AtomicLong(System.nanoTime());
    LeiosFetchLinks links = new LeiosFetchLinks(50, clock::get);
    links.register(SRC, peer.clientFetch(), clock.get() - AGED_NANOS);
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(slow.point, SRC);
    LeiosRelayStore local = new LeiosRelayStore();
    local.putEb(slow.point, slow.eb);
    CountingFresh fresh = new CountingFresh(ClosureFetchOutcome.CONNECT_FAILED);

    links.fetch(SRC, slow.point, local, 200_000_000L, c -> {}, W42, NO_BOUND, book, fresh);
    clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(51));
    assertFalse(links.lendable(SRC));
    assertTrue(links.linkFor(SRC).overdue(), "owed past the bound: overdue, not lent");
    assertFalse(links.linkFor(SRC).retired(), "the count is still known: not permanent");
    release.countDown(); // the reply arrives after all, and is read off as the owed one
    peer.awaitTxReplies(1);
    await(() -> links.lendable(SRC), "the overdue link re-arms once nothing is owed");
    assertFalse(links.linkFor(SRC).overdue());
    assertEquals(0, links.linkFor(SRC).owed());
    assertFalse(peer.client.isClosed(), "an overdue link never closes the intake connection");
    assertTrue(links.status().contains("overdue=1 retired=0"), links.status());
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) an unexpected failure leaves the count unknown: retired for good, intake up")
  void unknownCountRetiresTheLinkForGood() throws Exception {
    Fixture fx = fixture(2, 28);
    Fixture other = fixture(2, 29);
    LeiosRelayStore serving = new LeiosRelayStore();
    for (Fixture f : List.of(fx, other)) {
      serving.putEb(f.point, f.eb);
      serving.putTxs(f.point, f.txs);
    }
    Peer peer = peer(serving, null, null, W42);
    LeiosFetchLinks links = new LeiosFetchLinks();
    links.register(SRC, peer.clientFetch(), System.nanoTime() - AGED_NANOS);
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(fx.point, SRC);
    book.recordClosure(other.point, SRC);
    CountingFresh fresh = new CountingFresh(ClosureFetchOutcome.CONNECT_FAILED);
    java.util.function.LongUnaryOperator broken =
        slot -> {
          throw new IllegalStateException("a failure outside the body check");
        };

    links.fetch(
        SRC, fx.point, new LeiosRelayStore(), TIMEOUT_NANOS, c -> {}, W42, broken, book, fresh);

    assertTrue(links.linkFor(SRC).retired());
    assertEquals(1, fresh.calls.get(), "the pull still got its fresh dial");
    Thread.sleep(100);
    assertFalse(links.lendable(SRC), "an unknown count is never trusted again on this connection");
    links.fetch(
        SRC,
        other.point,
        new LeiosRelayStore(),
        TIMEOUT_NANOS,
        c -> {},
        W42,
        NO_BOUND,
        book,
        fresh);
    assertEquals(2, fresh.calls.get());
    assertFalse(peer.client.isClosed(), "retiring never closes the intake connection");
    assertTrue(links.status().contains("retired=1"), links.status());
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) a timeout on the EB request owes that reply too; read off, the link pairs")
  void ebRequestTimeoutIsOwed() throws Exception {
    Fixture slow = fixture(2, 30);
    Fixture later = fixture(2, 31);
    LeiosRelayStore serving = new LeiosRelayStore();
    for (Fixture f : List.of(slow, later)) {
      serving.putEb(f.point, f.eb);
      serving.putTxs(f.point, f.txs);
    }
    Peer peer = peer(serving, null, null, W42);
    CountDownLatch release = new CountDownLatch(1);
    peer.blockLatch = release; // upstream holds the EB-body reply back
    LeiosFetchLinks links = new LeiosFetchLinks();
    links.register(SRC, peer.clientFetch(), System.nanoTime() - AGED_NANOS);
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(slow.point, SRC);
    book.recordClosure(later.point, SRC);
    LeiosRelayStore local = new LeiosRelayStore(); // no body held: the EB request goes first
    CountingFresh fresh = new CountingFresh(ClosureFetchOutcome.CONNECT_FAILED);

    ClosureFetchOutcome first =
        links.fetch(SRC, slow.point, local, 200_000_000L, c -> {}, W42, NO_BOUND, book, fresh);
    assertEquals(ClosureFetchOutcome.CONNECT_FAILED, first, "the link fell short, fresh ran");
    assertEquals(1, links.linkFor(SRC).owed(), "the unanswered EB request is owed");
    assertFalse(links.lendable(SRC));

    peer.blockLatch = null;
    release.countDown();
    await(() -> links.lendable(SRC), "the late EB-body reply was read off");
    ClosureFetchOutcome outcome =
        links.fetch(SRC, later.point, local, TIMEOUT_NANOS, c -> {}, W42, NO_BOUND, book, fresh);
    assertEquals(ClosureFetchOutcome.SERVED, outcome, "the next body paired with its request");
    assertTrue(local.hasTxs(later.point));
    assertFalse(peer.client.isClosed());
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) a cancelled link pull gives the source's claim back: the next rung may use it")
  void cancelledLinkPullReleasesTheSourceClaim() throws Exception {
    Fixture fx = fixture(2, 32);
    Fixture next = fixture(2, 33);
    LeiosRelayStore serving = new LeiosRelayStore();
    for (Fixture f : List.of(fx, next)) {
      serving.putEb(f.point, f.eb);
      serving.putTxs(f.point, f.txs);
    }
    CountDownLatch release = new CountDownLatch(1);
    Peer peer = peer(serving, p -> p.equals(fx.point) ? release : null);
    LeiosFetchLinks links = new LeiosFetchLinks();
    links.register(SRC, peer.clientFetch(), System.nanoTime() - AGED_NANOS);
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(fx.point, SRC);
    book.recordClosure(next.point, SRC);
    LeiosRelayStore local = new LeiosRelayStore();
    local.putEb(fx.point, fx.eb);
    CountingFresh fresh = new CountingFresh(ClosureFetchOutcome.SERVED);
    LeiosClosureSource other = new LeiosClosureSource("other.example", 3001, 164);

    LeiosClosurePuller.Dialer racer =
        LeiosClosureSources.of(SRC, List.of(other))
            .racingDialer(
                (s, p, timeout, connection) -> {
                  if (s.equals(other)) {
                    if (!p.equals(fx.point)) {
                      return ClosureFetchOutcome.EB_ABSENT; // only SRC can serve `next`
                    }
                    try {
                      peer.awaitTxRequests(1);
                    } catch (InterruptedException e) {
                      Thread.currentThread().interrupt();
                    }
                    return ClosureFetchOutcome.SERVED;
                  }
                  return links.fetch(s, p, local, timeout, connection, W36, null, book, fresh);
                },
                LeiosClosureSources.AttemptObserver.NONE,
                2);

    assertTrue(racer.pull(fx.point, 5_000_000_000L, 0), "the other source won rung 0");
    // The cancelled link pull still waits for its reply (the link is busy), but SRC's claim is
    // back: the next race may dial SRC again, and over a busy link that is a fresh dial.
    assertTrue(racer.pull(next.point, 5_000_000_000L, 0), "SRC answered the next race");
    assertEquals(1, fresh.calls.get(), "SRC was claimed again while its link pull lingered");
    release.countDown();
    await(() -> links.lendable(SRC), "the lingering pull read its reply and gave the link back");
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) a half-received owed reply is not counted; the whole item is")
  void halfReceivedReplyIsNotCounted() throws Exception {
    Fixture fx = fixture(1, 23);
    Peer peer = peer(fx.serving, null);
    LeiosFetchLinks links = new LeiosFetchLinks();
    links.register(SRC, peer.clientFetch(), System.nanoTime() - AGED_NANOS);
    links.oweForTest(SRC, 1);
    byte[] item = {(byte) 0x82, 0x01, 0x44, 1, 2, 3, 4}; // [1, h'01020304']
    com.zw3rk.bean.network.mux.MuxChannel upstream =
        peer.server.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID);

    upstream.send(java.util.Arrays.copyOfRange(item, 0, 3));
    Thread.sleep(100);
    assertFalse(links.lendable(SRC), "half an item is not a reply");
    assertEquals(1, links.linkFor(SRC).owed());

    upstream.send(java.util.Arrays.copyOfRange(item, 3, item.length));
    await(() -> links.lendable(SRC), "the completed item settles the count");
    assertEquals(0, links.linkFor(SRC).owed());
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) a short reply answers its request: the link is lent again at once (L3)")
  void shortReplyDoesNotRestTheLink() throws Exception {
    Fixture fx = fixture(2, 24);
    Peer peer = peer(fx.serving, null);
    peer.shortReplies = true;
    LeiosFetchLinks links = new LeiosFetchLinks();
    links.register(SRC, peer.clientFetch(), System.nanoTime() - AGED_NANOS);
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(fx.point, SRC);
    LeiosRelayStore local = new LeiosRelayStore();
    local.putEb(fx.point, fx.eb);
    CountingFresh fresh = new CountingFresh(ClosureFetchOutcome.SERVED);

    links.fetch(SRC, fx.point, local, TIMEOUT_NANOS, c -> {}, W36, null, book, fresh);

    assertEquals(1, fresh.calls.get(), "the short link pull fell back to a fresh dial");
    assertEquals(0, links.linkFor(SRC).owed(), "every request was answered");
    assertTrue(links.lendable(SRC), "no rest: the link is in step");
  }

  // ---------------------------------------------------------------------------------------------
  // Interrupts (review L1): a link pull never writes on an interrupted thread
  // ---------------------------------------------------------------------------------------------

  @Test
  @Timeout(30)
  @DisplayName("(+) a racer that lost cancels a link pull by flag: its thread is not interrupted")
  void racerCancelDoesNotInterruptALinkPull() throws Exception {
    Fixture fx = fixture(2, 25);
    CountDownLatch release = new CountDownLatch(1);
    Peer peer = peer(fx.serving, p -> release);
    LeiosFetchLinks links = new LeiosFetchLinks();
    links.register(SRC, peer.clientFetch(), System.nanoTime() - AGED_NANOS);
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(fx.point, SRC);
    LeiosRelayStore local = new LeiosRelayStore();
    local.putEb(fx.point, fx.eb);
    CountingFresh fresh = new CountingFresh(ClosureFetchOutcome.FETCH_FAILED);
    LeiosClosureSource other = new LeiosClosureSource("other.example", 3001, 164);
    AtomicBoolean interruptedAfterLinkPull = new AtomicBoolean();
    CountDownLatch linkPullDone = new CountDownLatch(1);

    LeiosClosurePuller.Dialer racer =
        LeiosClosureSources.of(SRC, List.of(other))
            .racingDialer(
                (s, p, timeout, connection) -> {
                  if (s.equals(other)) {
                    try {
                      peer.awaitTxRequests(1); // win only once the link pull is in flight
                    } catch (InterruptedException e) {
                      Thread.currentThread().interrupt();
                    }
                    return ClosureFetchOutcome.SERVED;
                  }
                  ClosureFetchOutcome o =
                      links.fetch(s, p, local, timeout, connection, W36, null, book, fresh);
                  interruptedAfterLinkPull.set(Thread.currentThread().isInterrupted());
                  linkPullDone.countDown();
                  return o;
                },
                LeiosClosureSources.AttemptObserver.NONE,
                2);

    assertTrue(racer.pull(fx.point, 5_000_000_000L, 0), "the other source won");
    release.countDown();
    assertTrue(linkPullDone.await(10, TimeUnit.SECONDS));

    assertFalse(interruptedAfterLinkPull.get(), "the loser on a link was never interrupted");
    assertFalse(peer.client.isClosed(), "so its intake socket stayed open");
    assertEquals(0, fresh.calls.get(), "a cancelled link pull does not dial fresh");
    assertEquals(0, links.linkFor(SRC).owed(), "its reply was read: the link is in step");
  }

  @Test
  @Timeout(30)
  @DisplayName(
      "(+) interrupted after the handle is published: no request (not even the EB) goes out")
  void interruptBeforeTheFirstRequestSendsNothing() throws Exception {
    Fixture fx = fixture(2, 26);
    Peer peer = peer(fx.serving, null);
    LeiosFetchLinks links = new LeiosFetchLinks();
    links.register(SRC, peer.clientFetch(), System.nanoTime() - AGED_NANOS);
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(fx.point, SRC);
    CountingFresh fresh = new CountingFresh(ClosureFetchOutcome.SERVED);
    try {
      links.fetch(
          SRC,
          fx.point,
          new LeiosRelayStore(), // body not held: the EB request would be the first write
          TIMEOUT_NANOS,
          handle -> Thread.currentThread().interrupt(),
          W36,
          null,
          book,
          fresh);
    } finally {
      assertTrue(Thread.interrupted(), "the interrupt is left for the caller");
    }
    assertEquals(0, peer.bodyRequests.get() + peer.txRequests.get(), "nothing was written");
    assertEquals(0, fresh.calls.get(), "an interrupted pull does not dial fresh");
    assertFalse(peer.client.isClosed());
    assertEquals(0, links.linkFor(SRC).owed());
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) an already-interrupted thread never borrows a link: fresh dial")
  void interruptedThreadSkipsTheLink() throws Exception {
    Fixture fx = fixture(2, 27);
    Peer peer = peer(fx.serving, null);
    LeiosFetchLinks links = new LeiosFetchLinks();
    links.register(SRC, peer.clientFetch(), System.nanoTime() - AGED_NANOS);
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(fx.point, SRC);
    CountingFresh fresh = new CountingFresh(ClosureFetchOutcome.SERVED);
    Thread.currentThread().interrupt();
    try {
      links.fetch(
          SRC, fx.point, new LeiosRelayStore(), TIMEOUT_NANOS, c -> {}, W36, null, book, fresh);
    } finally {
      Thread.interrupted();
    }
    assertEquals(1, fresh.calls.get());
    assertEquals(0, peer.bodyRequests.get() + peer.txRequests.get());
  }

  // ---------------------------------------------------------------------------------------------
  // Harness
  // ---------------------------------------------------------------------------------------------

  private static final WireGeneration W42 = WireGeneration.W42;

  private static final WireGeneration W36 = WireGeneration.W36;

  private record Fixture(
      DemoPoint point, DemoLeiosFetch.Block eb, List<byte[]> txs, LeiosRelayStore serving) {}

  private static Fixture fixture(int n, int seed) {
    List<byte[]> txs = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      txs.add(new byte[] {(byte) i, (byte) seed, 0x5a, (byte) n});
    }
    DemoLeiosFetch.Block eb =
        new DemoLeiosFetch.Block(
            txs.stream().map(b -> new DemoLeiosFetch.TxRef(Blake2b.hash256(b), b.length)).toList());
    DemoPoint point = new DemoPoint(1000 + seed, eb.computeEbHash());
    LeiosRelayStore serving = new LeiosRelayStore();
    serving.putEb(point, eb);
    serving.putTxs(point, txs);
    return new Fixture(point, eb, txs, serving);
  }

  /** A fresh dial stand-in that counts its calls. */
  private static final class CountingFresh implements LeiosFetchLinks.FreshFetch {
    final AtomicInteger calls = new AtomicInteger();
    final ClosureFetchOutcome answer;

    CountingFresh(ClosureFetchOutcome answer) {
      this.answer = answer;
    }

    @Override
    public ClosureFetchOutcome fetch(
        LeiosClosureSource source,
        DemoPoint point,
        long replyTimeoutNanos,
        java.util.function.Consumer<AutoCloseable> connection) {
      calls.incrementAndGet();
      return answer;
    }
  }

  /** Which points' tx replies wait on a latch (null: answer at once). */
  @FunctionalInterface
  private interface Gate {
    CountDownLatch latchFor(DemoPoint point);
  }

  /** One connected loopback peer: a fetch server (and optionally a notify server) on its side. */
  private static final class Peer implements AutoCloseable {
    final Mux client;
    final Mux server;
    final AtomicInteger bodyRequests = new AtomicInteger();
    final AtomicInteger txRequests = new AtomicInteger();
    final AtomicInteger txReplies = new AtomicInteger();

    /** Answer every tx request with no txs (a short reply, every request still answered). */
    volatile boolean shortReplies;

    /** When set, every EB-body request waits on it before the reply goes out. */
    volatile CountDownLatch blockLatch;

    final AtomicInteger blockReplies = new AtomicInteger();

    private final ServerSocket listener;
    private final Socket clientSocket;
    private final Socket serverSocket;
    private final AtomicBoolean running = new AtomicBoolean(true);

    Peer(LeiosRelayStore serving, Gate gate, LeiosRelayStore notifying, WireGeneration wire)
        throws IOException {
      listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
      clientSocket = new Socket(listener.getInetAddress(), listener.getLocalPort());
      serverSocket = listener.accept();
      client =
          new Mux(new StreamBearer(clientSocket.getInputStream(), clientSocket.getOutputStream()));
      server =
          new Mux(new StreamBearer(serverSocket.getInputStream(), serverSocket.getOutputStream()));
      client.start();
      server.start();
      DemoLeiosFetchServer.Store store =
          new DemoLeiosFetchServer.Store() {
            @Override
            public Optional<DemoLeiosFetch.Block> block(DemoPoint p) {
              bodyRequests.incrementAndGet();
              CountDownLatch latch = blockLatch;
              if (latch != null) {
                try {
                  latch.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
              }
              Optional<DemoLeiosFetch.Block> out = serving.block(p);
              blockReplies.incrementAndGet();
              return out;
            }

            @Override
            public List<byte[]> txs(DemoPoint p, List<DemoLeiosFetch.ChunkBitmap> bitmaps) {
              txRequests.incrementAndGet();
              CountDownLatch latch = gate == null ? null : gate.latchFor(p);
              if (latch != null) {
                try {
                  latch.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
              }
              List<byte[]> out = shortReplies ? List.of() : serving.txs(p, bitmaps);
              txReplies.incrementAndGet();
              return out;
            }
          };
      Thread.ofVirtual()
          .start(
              () -> {
                try {
                  new DemoLeiosFetchServer(
                          server.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID),
                          store,
                          "test-peer",
                          com.zw3rk.bean.network.protocols.ProtocolViolationLog.shared(),
                          wire)
                      .serve(running::get);
                } catch (RuntimeException ended) {
                  // connection over
                }
              });
      if (notifying != null) {
        DemoLeiosNotifyServer.Source source = notifying.notificationSource();
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    new DemoLeiosNotifyServer(
                            server.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID), source)
                        .serve(running::get);
                  } catch (RuntimeException ended) {
                    // connection over
                  }
                });
      }
    }

    com.zw3rk.bean.network.mux.MuxChannel clientFetch() {
      return client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID);
    }

    void awaitTxRequests(int n) throws InterruptedException {
      await(() -> txRequests.get() >= n, "tx requests reached the peer");
    }

    void awaitTxReplies(int n) throws InterruptedException {
      await(() -> txReplies.get() >= n, "tx replies left the peer");
    }

    @Override
    public void close() throws IOException {
      running.set(false);
      client.close();
      server.close();
      clientSocket.close();
      serverSocket.close();
      listener.close();
    }
  }

  private Peer peer(LeiosRelayStore serving, Gate gate) throws IOException {
    return peer(serving, gate, null);
  }

  private Peer peer(LeiosRelayStore serving, Gate gate, LeiosRelayStore notifying)
      throws IOException {
    return peer(serving, gate, notifying, W36);
  }

  private Peer peer(
      LeiosRelayStore serving, Gate gate, LeiosRelayStore notifying, WireGeneration wire)
      throws IOException {
    Peer p = new Peer(serving, gate, notifying, wire);
    closeables.add(p);
    return p;
  }

  /** An accept-loop upstream that handshakes and serves LeiosNotify from {@code notifying}. */
  private static final class HandshakingUpstream implements AutoCloseable {
    private final ServerSocket listener;
    private final List<Socket> accepted = new CopyOnWriteArrayList<>();
    private volatile boolean running = true;

    HandshakingUpstream(LeiosRelayStore notifying) throws IOException {
      listener = new ServerSocket(0, 8, InetAddress.getLoopbackAddress());
      Thread.ofVirtual()
          .start(
              () -> {
                while (running) {
                  try {
                    Socket s = listener.accept();
                    accepted.add(s);
                    Thread.ofVirtual().start(() -> serveOne(s, notifying));
                  } catch (IOException closed) {
                    return;
                  }
                }
              });
    }

    private void serveOne(Socket s, LeiosRelayStore notifying) {
      try {
        Mux mux = new Mux(new StreamBearer(s.getInputStream(), s.getOutputStream()));
        mux.start();
        HandshakeServer.respond(mux.responderChannel(MiniProtocolId.HANDSHAKE), 164);
        // The intake probes keep-alive before it settles on the connection.
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    new com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer(
                            mux.responderChannel(MiniProtocolId.KEEP_ALIVE))
                        .run();
                  } catch (RuntimeException ended) {
                    // connection over
                  }
                });
        new DemoLeiosNotifyServer(
                mux.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID),
                notifying.notificationSource())
            .serve(() -> running);
      } catch (RuntimeException | IOException ended) {
        // connection over
      }
    }

    int port() {
      return listener.getLocalPort();
    }

    void dropConnections() throws IOException {
      running = false;
      listener.close();
      for (Socket s : accepted) {
        s.close();
      }
    }

    @Override
    public void close() throws IOException {
      dropConnections();
    }
  }

  private static void await(BooleanSupplier condition, String what) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("timed out waiting: " + what);
      }
      Thread.sleep(5);
    }
  }

  private static void closeQuietly(AutoCloseable c) {
    try {
      c.close();
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }

  private static int deadPort() throws IOException {
    try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      return s.getLocalPort();
    }
  }

  /** A 48-byte vote signature carrying the compressed-G1 flag, which the vote decoder requires. */
  private static byte[] flaggedSig() {
    byte[] sig = new byte[48];
    sig[0] = (byte) 0x80;
    return sig;
  }
}
