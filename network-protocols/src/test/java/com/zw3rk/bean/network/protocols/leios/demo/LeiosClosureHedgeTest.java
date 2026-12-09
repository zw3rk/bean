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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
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
 * {@link LeiosClosureHedge}: a stalled in-window closure request no longer holds its point for the
 * full reply bound. Measured live (one hour, 144 EBs): 17 EBs hit a 1500 ms request stall, and a
 * traced EB waited 1.5 s on one peer while another could serve the whole closure in 437 ms.
 *
 * <p>Pinned here: a stalled source is hedged to the next eligible one after {@code hedgeMs}; a
 * closure offer arriving mid-race joins it; the standing on-offer pull starts the race beside it
 * after {@code hedgeMs}; offer-exclusive/offer-only eligibility holds for hedges; a non-offerer is
 * never asked over a standing intake link; losers are cancelled; hedging is bounded; and {@code
 * hedgeMs=0} is the old behaviour.
 */
final class LeiosClosureHedgeTest {

  private static final DemoPoint POINT = new DemoPoint(1581003, new byte[] {1, 2, 3});
  private static final LeiosClosureSource A = new LeiosClosureSource("a.example", 3001, 164);
  private static final LeiosClosureSource B = new LeiosClosureSource("b.example", 3001, 164);
  private static final LeiosClosureSource C = new LeiosClosureSource("c.example", 3001, 164);
  private static final LeiosClosureSources RING = LeiosClosureSources.of(A, List.of(B, C));

  /** The in-window reply bound the live ladder uses. */
  private static final long BUDGET_NANOS = 1_500_000_000L;

  private final List<String> timerLines = new CopyOnWriteArrayList<>();
  private final List<AutoCloseable> closeables = new ArrayList<>();

  @AfterEach
  void tearDown() throws Exception {
    ClosurePullTimers.install(null);
    for (AutoCloseable c : closeables) {
      c.close();
    }
  }

  // ---------------------------------------------------------------------------------------------
  // (a) a stalled source is hedged
  // ---------------------------------------------------------------------------------------------

  @Test
  @Timeout(30)
  @DisplayName("(+) THE FIX: a stalled first offerer is hedged; held at ≈ hedgeMs + 2nd latency")
  void stalledSourceIsHedgedToTheNextOfferer() throws Exception {
    ClosurePullTimers.install(new ClosurePullTimers(timerLines::add, () -> 0L, Long.MAX_VALUE));
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(POINT, A);
    book.recordClosure(POINT, B);
    CountDownLatch never = new CountDownLatch(1);
    Dials dials = new Dials();
    LeiosClosureHedge hedge = new LeiosClosureHedge(100);

    long t0 = System.nanoTime();
    boolean held =
        RING.racingDialer(
                dials.fetcher(
                    Map.of(
                        A, () -> stall(never),
                        B, () -> answer(50, ClosureFetchOutcome.SERVED),
                        C, () -> ClosureFetchOutcome.SERVED)),
                LeiosClosureSources.AttemptObserver.NONE,
                1, // a one-wide wave: only the hedge can reach B
                book,
                hedge)
            .pull(POINT, BUDGET_NANOS, 0);
    long ms = millisSince(t0);

    assertTrue(held, "B served the closure");
    assertTrue(ms >= 90 && ms < 900, "held at ≈ hedgeMs + B's latency, not 1500 ms: " + ms);
    assertEquals(List.of(A, B), dials.order(), "A first (the wave), then B (the hedge), never C");
    assertTrue(hedge.status().contains("hedges=1 won=1"), hedge.status());
    poll(() -> timerLines.size() == 2, "both pulls report a closure-pull line");
    assertTrue(
        timerLines.stream().anyMatch(l -> l.contains("path=HEDGE") && l.contains("src=" + B)),
        String.valueOf(timerLines));
    assertTrue(
        timerLines.stream()
            .anyMatch(l -> l.contains("path=RACE") && l.contains("outcome=RACE_ABANDONED")),
        "the stalled loser ran until the win and was then abandoned: " + timerLines);
  }

  // ---------------------------------------------------------------------------------------------
  // (b) a closure offer arriving mid-race joins it
  // ---------------------------------------------------------------------------------------------

  @Test
  @Timeout(30)
  @DisplayName("(+) a closure offer arriving mid-race joins at once, not at the next rung")
  void lateClosureOfferJoinsTheRace() throws Exception {
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(POINT, A);
    CountDownLatch never = new CountDownLatch(1);
    CountDownLatch aDialled = new CountDownLatch(1);
    Dials dials = new Dials();
    // A long interval: only the offer, never the timer, can bring B in within the budget.
    LeiosClosureHedge hedge = new LeiosClosureHedge(10_000);
    List<LeiosClosureSource> directed = new CopyOnWriteArrayList<>();
    book.setListener(hedge.offerListener((p, s) -> directed.add(s)));
    LeiosClosurePuller.Dialer dialer =
        withProperty(
            LeiosClosureSources.OFFER_EXCLUSIVE_PROPERTY,
            () ->
                RING.racingDialer(
                    dials.fetcher(
                        Map.of(
                            A,
                            () -> {
                              aDialled.countDown();
                              return stall(never);
                            },
                            B,
                            () -> answer(30, ClosureFetchOutcome.SERVED),
                            C,
                            () -> ClosureFetchOutcome.SERVED)),
                    LeiosClosureSources.AttemptObserver.NONE,
                    8,
                    book,
                    hedge));

    AtomicBoolean held = new AtomicBoolean();
    AtomicLong heldAt = new AtomicLong();
    Thread race =
        Thread.ofVirtual()
            .start(
                () -> {
                  held.set(dialer.pull(POINT, 3_000_000_000L, 0));
                  heldAt.set(System.nanoTime());
                });
    assertTrue(aDialled.await(5, TimeUnit.SECONDS));
    poll(() -> hedge.liveRaces() == 1, "the race registered for offers");
    long offeredAt = System.nanoTime();
    book.recordClosure(POINT, B); // B's closure offer lands mid-race
    race.join(10_000);

    assertTrue(held.get(), "B joined and served");
    long ms = (heldAt.get() - offeredAt) / 1_000_000L;
    assertTrue(ms < 1_000, "the offer joined at once; held " + ms + " ms after it");
    assertEquals(List.of(A, B), dials.order(), "offer-exclusive: never a blind C");
    assertTrue(directed.isEmpty(), "the race took the offer; no second dial at B: " + directed);
    assertTrue(hedge.status().contains("joins=1 join-won=1"), hedge.status());
    assertEquals(0, hedge.liveRaces(), "the race deregistered");

    // No race live any more: the next offer goes to the offer-directed dial, as before.
    book.recordClosure(POINT, C);
    assertEquals(List.of(C), directed);
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) offer-exclusive: with a closure offer known, the timer never adds a blind peer")
  void offerExclusiveHedgesOnlyClosureOfferers() throws Exception {
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(POINT, A);
    book.recordBody(POINT, B);
    CountDownLatch never = new CountDownLatch(1);
    Dials dials = new Dials();
    LeiosClosurePuller.Dialer dialer =
        withProperty(
            LeiosClosureSources.OFFER_EXCLUSIVE_PROPERTY,
            () ->
                RING.racingDialer(
                    dials.fetcher(Map.of(A, () -> stall(never))),
                    LeiosClosureSources.AttemptObserver.NONE,
                    8,
                    book,
                    new LeiosClosureHedge(50)));

    assertFalse(dialer.pull(POINT, 500_000_000L, 0), "A stalls and nobody else is eligible");
    assertEquals(List.of(A), dials.order(), "no body-offerer, no blind peer");
    never.countDown();
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) offer-only: a hedge may reach a body-offerer, never a peer that did not offer")
  void offerOnlyHedgesNeverGoBlind() throws Exception {
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(POINT, A);
    book.recordBody(POINT, B);
    CountDownLatch never = new CountDownLatch(1);
    Dials dials = new Dials();
    LeiosClosurePuller.Dialer dialer =
        withProperty(
            LeiosClosureSources.OFFER_ONLY_PROPERTY,
            () ->
                RING.racingDialer(
                    dials.fetcher(Map.of(A, () -> stall(never), B, () -> stall(never))),
                    LeiosClosureSources.AttemptObserver.NONE,
                    1,
                    book,
                    new LeiosClosureHedge(50)));

    assertFalse(dialer.pull(POINT, 500_000_000L, 0));
    assertEquals(List.of(A, B), dials.order(), "the body-offerer is eligible, blind C is not");
    never.countDown();
  }

  // ---------------------------------------------------------------------------------------------
  // (c) hedgeMs=0 is the old behaviour
  // ---------------------------------------------------------------------------------------------

  @Test
  @Timeout(30)
  @DisplayName("(-) hedgeMs=0: the stalled source holds the rung for its whole budget, as before")
  void zeroHedgeIsTheOldBehaviour() throws Exception {
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(POINT, A);
    book.recordClosure(POINT, B);
    for (LeiosClosureHedge off : List.of(LeiosClosureHedge.OFF, new LeiosClosureHedge(0))) {
      CountDownLatch never = new CountDownLatch(1);
      Dials hedgedOff = new Dials();
      Dials legacy = new Dials();
      Map<LeiosClosureSource, java.util.function.Supplier<ClosureFetchOutcome>> script =
          Map.of(A, () -> stall(never), B, () -> ClosureFetchOutcome.SERVED);

      long t0 = System.nanoTime();
      boolean held =
          RING.racingDialer(
                  hedgedOff.fetcher(script),
                  LeiosClosureSources.AttemptObserver.NONE,
                  1,
                  book,
                  off)
              .pull(POINT, 500_000_000L, 0);
      long ms = millisSince(t0);
      boolean legacyHeld =
          RING.racingDialer(
                  legacy.fetcher(script), LeiosClosureSources.AttemptObserver.NONE, 1, book)
              .pull(POINT, 500_000_000L, 0);

      assertFalse(held, "no hedge: the rung waits out its budget on A");
      assertEquals(legacyHeld, held);
      assertTrue(ms >= 450, "the rung ran its full budget: " + ms);
      assertEquals(List.of(A), hedgedOff.order(), "B is never asked inside the rung");
      assertEquals(hedgedOff.order(), legacy.order(), "identical to the un-hedged dialer");
      assertFalse(off.enabled());
      LeiosOfferBook.OfferListener directed = (p, s) -> {};
      assertSame(directed, off.offerListener(directed), "the book listener is unchanged");
      never.countDown();
    }

    // The standing-pull hedge is a no-op too.
    LeiosRelayStore store = new LeiosRelayStore();
    AtomicInteger rungs = new AtomicInteger();
    LeiosClosurePuller puller = puller(store, rungs, LeiosClosureHedge.OFF);
    puller.closureOffered(POINT);
    puller.hedgeStandingPull(POINT);
    assertEquals(0, puller.pendingCount(), "no hedge entry when hedging is off");
    Thread.sleep(200);
    assertEquals(0, rungs.get());
  }

  @Test
  @DisplayName("(+) the properties: defaults, kill switch, and malformed values")
  void properties() {
    assertEquals(250, LeiosClosureHedge.resolveHedgeMillis(null));
    assertEquals(0, LeiosClosureHedge.resolveHedgeMillis("0"));
    assertEquals(400, LeiosClosureHedge.resolveHedgeMillis(" 400 "));
    assertEquals(250, LeiosClosureHedge.resolveHedgeMillis("-1"));
    assertEquals(250, LeiosClosureHedge.resolveHedgeMillis("fast"));
    assertEquals(1_500, LeiosClosureHedge.resolveInWindowReplyMillis(null));
    assertEquals(2_000, LeiosClosureHedge.resolveInWindowReplyMillis("2000"));
    assertEquals(1_500, LeiosClosureHedge.resolveInWindowReplyMillis("0"));
    assertEquals(1_500, LeiosClosureHedge.resolveInWindowReplyMillis("x"));
    assertEquals(
        LeiosClosurePuller.IN_WINDOW_REPLY_TIMEOUT_NANOS,
        LeiosEbFollower.STANDING_OFFER_PULL_BUDGET_NANOS,
        "the default in-window bound is unchanged");
  }

  // ---------------------------------------------------------------------------------------------
  // (d) never a link for a non-closure-offerer
  // ---------------------------------------------------------------------------------------------

  @Test
  @Timeout(30)
  @DisplayName("(-) SAFETY: a hedge to a body-only offerer dials fresh, never its intake link")
  void hedgeNeverUsesALinkForANonClosureOfferer() throws Exception {
    Fixture fx = fixture(2, 7);
    CountDownLatch aRelease = new CountDownLatch(1);
    LinkPeer peerA = linkPeer(fx.serving, aRelease);
    LinkPeer peerB = linkPeer(fx.serving, null);
    LeiosFetchLinks links = new LeiosFetchLinks();
    links.register(A, peerA.loop.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID), 0L);
    links.register(B, peerB.loop.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID), 0L);
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(fx.point, A); // A may be asked over its link
    book.recordBody(fx.point, B); // B offered the body only: a request could kill its link
    LeiosRelayStore local = new LeiosRelayStore();
    List<LeiosClosureSource> fresh = new CopyOnWriteArrayList<>();
    LeiosFetchLinks.FreshFetch freshDial =
        (source, point, timeout, connection) -> {
          fresh.add(source);
          return ClosureFetchOutcome.SERVED;
        };

    boolean held =
        LeiosClosureSources.of(A, List.of(B))
            .racingDialer(
                (s, p, timeout, connection) ->
                    links.fetch(
                        s, p, local, timeout, connection, WireGeneration.W36, null, book,
                        freshDial),
                LeiosClosureSources.AttemptObserver.NONE,
                1,
                book,
                new LeiosClosureHedge(100))
            .pull(fx.point, BUDGET_NANOS, 0);

    assertTrue(held, "the hedge to B served (over a fresh dial)");
    poll(() -> peerA.txRequests.get() >= 1, "A was asked over its link (it offered the closure)");
    assertEquals(List.of(B), fresh, "B was dialled fresh");
    assertEquals(0, peerB.requests.get(), "nothing ever went over B's intake link");
    aRelease.countDown();
  }

  // ---------------------------------------------------------------------------------------------
  // (e) losers cancelled; hedging bounded
  // ---------------------------------------------------------------------------------------------

  @Test
  @Timeout(30)
  @DisplayName("(+) every loser, wave or hedge, is cancelled and its connection closed")
  void hedgedLosersAreCancelled() throws Exception {
    CountDownLatch never = new CountDownLatch(1);
    Map<LeiosClosureSource, AtomicInteger> closes = new ConcurrentHashMap<>();
    AtomicInteger finished = new AtomicInteger();
    LeiosClosureHedge hedge = new LeiosClosureHedge(60);

    boolean held =
        RING.racingDialer(
                (source, point, timeout, connection) -> {
                  AtomicInteger c = closes.computeIfAbsent(source, k -> new AtomicInteger());
                  connection.accept(c::incrementAndGet);
                  try {
                    return source.equals(C) ? ClosureFetchOutcome.SERVED : stall(never);
                  } finally {
                    finished.incrementAndGet();
                  }
                },
                LeiosClosureSources.AttemptObserver.NONE,
                1,
                null,
                hedge)
            .pull(POINT, BUDGET_NANOS, 0);

    assertTrue(held, "the second hedge (C) served");
    poll(() -> finished.get() == 3, "every dial ended — no leaked thread");
    assertTrue(closes.get(A).get() >= 1, "the wave's loser was closed");
    assertTrue(closes.get(B).get() >= 1, "the first hedge's loser was closed");
    assertEquals(1, never.getCount(), "the losers ended by cancellation, not by release");
    assertTrue(hedge.status().contains("hedges=2 won=1"), hedge.status());
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) bounded: a dead ring is asked once per source, then the rung waits it out")
  void hedgingIsBoundedByTheRing() throws Exception {
    CountDownLatch never = new CountDownLatch(1);
    Dials dials = new Dials();
    LeiosClosureHedge hedge = new LeiosClosureHedge(10);

    long t0 = System.nanoTime();
    boolean held =
        RING.racingDialer(
                dials.fetcher(
                    Map.of(A, () -> stall(never), B, () -> stall(never), C, () -> stall(never))),
                LeiosClosureSources.AttemptObserver.NONE,
                1,
                null,
                hedge)
            .pull(POINT, 400_000_000L, 0);

    assertFalse(held);
    assertTrue(millisSince(t0) >= 380, "the rung still ends at its budget, not earlier");
    assertEquals(3, dials.order().size(), "one dial per ring source, never more");
    assertEquals(Set.of(A, B, C), Set.copyOf(dials.order()));
    assertTrue(hedge.status().contains("hedges=2 "), hedge.status());
    never.countDown();
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) quick misses end the rung at once: hedging never holds a finished rung open")
  void allFailedEndsTheRung() {
    Dials dials = new Dials();
    long t0 = System.nanoTime();
    boolean held =
        RING.racingDialer(
                dials.fetcher(Map.of()), // every source answers EB_ABSENT at once
                LeiosClosureSources.AttemptObserver.NONE,
                3,
                null,
                new LeiosClosureHedge(200))
            .pull(POINT, BUDGET_NANOS, 0);
    assertFalse(held);
    assertTrue(millisSince(t0) < 1_000, "the rung returned once every dial answered");
  }

  // ---------------------------------------------------------------------------------------------
  // (f) the standing OFFER pull path
  // ---------------------------------------------------------------------------------------------

  @Test
  @Timeout(30)
  @DisplayName("(+) THE FIX: a standing on-offer pull not done within hedgeMs starts the race")
  void standingPullIsHedged() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    AtomicInteger rungs = new AtomicInteger();
    LeiosClosureHedge hedge = new LeiosClosureHedge(100);
    LeiosClosurePuller puller = puller(store, rungs, hedge);
    long t0 = System.nanoTime();
    puller.closureOffered(POINT);
    puller.hedgeStandingPull(POINT); // ...and the standing pull "stalls" from here on

    poll(() -> rungs.get() == 1, "the race started beside the stalled standing pull");
    long ms = millisSince(t0);
    assertTrue(ms >= 90 && ms < 1_000, "started at ≈ hedgeMs, not the 1500 ms bound: " + ms);
    puller.escalate(POINT); // the standing pull fell short later: no second ladder
    Thread.sleep(200);
    assertEquals(1, rungs.get());
    assertTrue(hedge.status().contains("standing=1 "), hedge.status());
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) a standing pull that completes stands the hedge down; a failed one engages it")
  void standingPullOutcomeSettlesTheHedge() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    AtomicInteger rungs = new AtomicInteger();
    LeiosClosurePuller puller = puller(store, rungs, new LeiosClosureHedge(300));

    puller.hedgeStandingPull(POINT);
    puller.standingPullHeld(POINT);
    assertEquals(0, puller.pendingCount(), "held: the hedge stood down");
    Thread.sleep(500);
    assertEquals(0, rungs.get(), "no race for a closure the standing link delivered");

    LeiosClosurePuller slow = puller(store, rungs, new LeiosClosureHedge(5_000));
    long t0 = System.nanoTime();
    slow.hedgeStandingPull(POINT);
    slow.escalate(POINT); // fell short before the interval: the race starts now
    poll(() -> rungs.get() == 1, "the escalation engaged the waiting hedge");
    assertTrue(millisSince(t0) < 1_000, "at once, not at the end of the hedge interval");
    Thread.sleep(200);
    assertEquals(1, rungs.get(), "one ladder, not two");
  }

  @Test
  @Timeout(60)
  @DisplayName("(+) THE FIX, end to end: the stalled standing pull is raced and stops after it")
  void standingOfferPullEndToEnd() throws Exception {
    // Two txs whose committed sizes force two requests: the first stalls on the standing peer.
    List<byte[]> txs = List.of(new byte[] {1, 9, 9}, new byte[] {2, 9, 9});
    DemoLeiosFetch.Block eb =
        new DemoLeiosFetch.Block(
            txs.stream().map(t -> new DemoLeiosFetch.TxRef(Blake2b.hash256(t), 300_000)).toList());
    DemoPoint point = new DemoPoint(4242, eb.computeEbHash());
    LeiosRelayStore serving = new LeiosRelayStore();
    serving.putEb(point, eb);
    serving.putTxs(point, txs);
    CountDownLatch firstRequest = new CountDownLatch(1);
    LinkPeer standing = linkPeer(serving, firstRequest);

    LeiosRelayStore local = new LeiosRelayStore();
    local.putEb(point, eb);
    AtomicLong raceAt = new AtomicLong();
    LeiosClosurePuller.Dialer race =
        (p, timeout) -> {
          raceAt.set(System.nanoTime());
          local.putTxs(p, txs); // another offerer served the whole closure
          firstRequest.countDown(); // ...and the standing peer's first reply then arrives
          return true;
        };
    List<String> acquired = new CopyOnWriteArrayList<>();
    LeiosClosurePuller puller =
        new LeiosClosurePuller(
            (p, t) -> false, local, () -> true, 0, new long[] {0}, 3, race, 600_000_000L);
    puller.armHedge(new LeiosClosureHedge(100));
    puller.setListener(
        new LeiosClosurePuller.AcquisitionListener() {
          @Override
          public void closureAcquired(DemoPoint p, String path) {
            acquired.add(path);
          }
        });

    long t0 = System.nanoTime();
    LeiosEbFollower.onBlockTxsOffer(
        new DemoLeiosNotify.BlockTxsOffer(point),
        standing.loop.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
        local,
        LeiosEbFollower.TARGETED_REPLY_TIMEOUT_NANOS,
        LeiosEbFollower.TARGETED_REPLY_TIMEOUT_NANOS,
        puller,
        null,
        WireGeneration.W36,
        slot -> Long.MAX_VALUE,
        new LeiosEbFollower.OfferTally());

    assertTrue(local.hasTxs(point));
    long raceMs = (raceAt.get() - t0) / 1_000_000L;
    assertTrue(raceMs >= 90 && raceMs < 600, "raced at ≈ hedgeMs: " + raceMs);
    assertEquals(1, standing.txRequests.get(), "the standing pull stopped before request two");
    poll(() -> !acquired.isEmpty(), "the race reported its acquisition");
    assertEquals(List.of("LADDER_0"), acquired, "the race, not the standing pull, acquired it");
  }

  // ---------------------------------------------------------------------------------------------
  // fixtures
  // ---------------------------------------------------------------------------------------------

  /** Records the dial order and answers from a per-source script (absent sources: EB_ABSENT). */
  private static final class Dials {
    private final List<LeiosClosureSource> order = new CopyOnWriteArrayList<>();

    LeiosClosureSources.RacingSourceFetcher fetcher(
        Map<LeiosClosureSource, java.util.function.Supplier<ClosureFetchOutcome>> script) {
      return (source, point, timeout, connection) -> {
        order.add(source);
        var answer = script.get(source);
        return answer == null ? ClosureFetchOutcome.EB_ABSENT : answer.get();
      };
    }

    List<LeiosClosureSource> order() {
      return List.copyOf(order);
    }
  }

  /**
   * A puller whose single in-window rung counts its dials and fails them after 400 ms, so the
   * ladder is still live when a test escalates behind it.
   */
  private static LeiosClosurePuller puller(
      LeiosRelayStore store, AtomicInteger rungs, LeiosClosureHedge hedge) {
    LeiosClosurePuller.Dialer counting =
        (point, timeout) -> {
          rungs.incrementAndGet();
          return answer(400, ClosureFetchOutcome.FETCH_FAILED).held();
        };
    LeiosClosurePuller puller =
        new LeiosClosurePuller(
            (point, timeout) -> false,
            store,
            () -> true,
            0,
            new long[] {0},
            3,
            counting,
            BUDGET_NANOS);
    puller.armHedge(hedge);
    return puller;
  }

  /** Park until cancelled (interrupt) or the backstop expires. */
  private static ClosureFetchOutcome stall(CountDownLatch release) {
    try {
      return release.await(20, TimeUnit.SECONDS)
          ? ClosureFetchOutcome.NO_EB_REPLY
          : ClosureFetchOutcome.FETCH_FAILED;
    } catch (InterruptedException cancelled) {
      Thread.currentThread().interrupt();
      return ClosureFetchOutcome.FETCH_FAILED;
    }
  }

  private static ClosureFetchOutcome answer(long afterMillis, ClosureFetchOutcome outcome) {
    try {
      Thread.sleep(afterMillis);
      return outcome;
    } catch (InterruptedException cancelled) {
      Thread.currentThread().interrupt();
      return ClosureFetchOutcome.FETCH_FAILED;
    }
  }

  private static long millisSince(long t0) {
    return (System.nanoTime() - t0) / 1_000_000L;
  }

  private static void poll(BooleanSupplier done, String what) throws InterruptedException {
    for (int i = 0; i < 400 && !done.getAsBoolean(); i++) {
      Thread.sleep(25);
    }
    assertTrue(done.getAsBoolean(), what);
  }

  /** {@code make} with {@code property=true}, restoring the prior value. */
  private static <T> T withProperty(String property, java.util.function.Supplier<T> make) {
    String prior = System.getProperty(property);
    System.setProperty(property, "true");
    try {
      return make.get();
    } finally {
      if (prior == null) {
        System.clearProperty(property);
      } else {
        System.setProperty(property, prior);
      }
    }
  }

  private record Fixture(DemoPoint point, LeiosRelayStore serving) {}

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
    return new Fixture(point, serving);
  }

  /** A loopback peer serving LeiosFetch from {@code serving}; tx replies wait on {@code gate}. */
  private static final class LinkPeer implements AutoCloseable {
    final LeiosNotifyLoopback loop;
    final AtomicInteger requests = new AtomicInteger();
    final AtomicInteger txRequests = new AtomicInteger();
    private final AtomicBoolean running = new AtomicBoolean(true);

    LinkPeer(LeiosRelayStore serving, CountDownLatch gate) throws java.io.IOException {
      loop = new LeiosNotifyLoopback();
      DemoLeiosFetchServer.Store store =
          new DemoLeiosFetchServer.Store() {
            @Override
            public Optional<DemoLeiosFetch.Block> block(DemoPoint p) {
              requests.incrementAndGet();
              return serving.block(p);
            }

            @Override
            public List<byte[]> txs(DemoPoint p, List<DemoLeiosFetch.ChunkBitmap> bitmaps) {
              requests.incrementAndGet();
              txRequests.incrementAndGet();
              if (gate != null) {
                try {
                  gate.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
              }
              return serving.txs(p, bitmaps);
            }
          };
      DemoLeiosFetchServer server =
          new DemoLeiosFetchServer(
              loop.server.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID),
              store,
              "test-peer",
              com.zw3rk.bean.network.protocols.ProtocolViolationLog.shared());
      Thread.ofVirtual()
          .start(
              () -> {
                try {
                  server.serve(running::get);
                } catch (RuntimeException ended) {
                  // connection over
                }
              });
    }

    @Override
    public void close() throws Exception {
      running.set(false);
      loop.close();
    }
  }

  private LinkPeer linkPeer(LeiosRelayStore serving, CountDownLatch gate) throws Exception {
    LinkPeer p = new LinkPeer(serving, gate);
    closeables.add(p);
    return p;
  }
}
