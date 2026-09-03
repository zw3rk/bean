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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Unit contract of {@link LeiosClosurePuller} — the 2026-07-17 closure-loss RCA strategy:
 * defer-then-pull (wait briefly for the peer's {@code BlockTxsOffer} before dialing), a
 * front-loaded throwaway-connection retry ladder shaped by the vote window, bounded concurrency,
 * and a clean bounded give-up. No sockets here (the dialer is a lambda); the wire-level behaviour
 * is pinned by {@code Regression_closure_error_kill_reset_isolation}.
 */
final class LeiosClosurePullerTest {

  private static DemoPoint point(int seed) {
    byte[] h = new byte[32];
    for (int i = 0; i < 32; i++) {
      h[i] = (byte) (seed + i);
    }
    return new DemoPoint(1000 + seed, h);
  }

  /** A store holding one EB body (no txs) at {@code point} — the bare-BlockOffer state. */
  private static LeiosRelayStore storeWithBody(DemoPoint p, List<byte[]> bodies) {
    LeiosRelayStore store = new LeiosRelayStore();
    store.putEb(p, ebOver(bodies));
    return store;
  }

  private static DemoLeiosFetch.Block ebOver(List<byte[]> bodies) {
    return new DemoLeiosFetch.Block(
        bodies.stream().map(b -> new DemoLeiosFetch.TxRef(Blake2b.hash256(b), b.length)).toList());
  }

  private static void poll(java.util.function.BooleanSupplier done) throws InterruptedException {
    for (int i = 0; i < 400 && !done.getAsBoolean(); i++) {
      Thread.sleep(25);
    }
    assertTrue(done.getAsBoolean(), "condition not reached within the poll budget");
  }

  // ---------------------------------------------------------------------------------------------
  // Schedule shape — the production constants must be front-loaded for the vote window.
  // ---------------------------------------------------------------------------------------------

  @Test
  void productionLadderIsFrontLoadedForTheVoteWindow() {
    // Upstream LeiosVoting.hs:84-91: lHdrWaitSlots = 3, lVoteWindowSlots = 4; :170,175: a vote is
    // TooLate iff currentSlot > announce+lHdrWait+lVoteWindow — i.e. votable through the END of
    // slot announce+7. Testnet slots are 1 s and the BlockOffer arrives ≈ the announce slot (the
    // upstream persists + offers the EB before the announcing header diffuses).
    long lHdrWaitSlots = 3;
    long lVoteWindowSlots = 4;
    long slotMillis = 1_000;
    long windowCloseMillis = (lHdrWaitSlots + lVoteWindowSlots + 1) * slotMillis; // end of aw+7

    assertEquals(2_000, LeiosClosurePuller.DEFER_MILLIS, "defer leaves room for in-window rungs");
    assertArrayEquals(
        new long[] {0, 1_000, 2_000, 5_000, 15_000, 30_000},
        LeiosClosurePuller.RUNG_OFFSETS_MILLIS,
        "front-loaded then salvage");

    // At least THREE rungs must complete (dial + bounded reply) before the vote window closes,
    // assuming the offer at ≈ announce: defer + offset + in-window reply bound ≤ window close.
    long inWindowReplyMillis = LeiosClosurePuller.IN_WINDOW_REPLY_TIMEOUT_NANOS / 1_000_000;
    long inWindow = 0;
    for (long off : LeiosClosurePuller.RUNG_OFFSETS_MILLIS) {
      if (LeiosClosurePuller.DEFER_MILLIS + off + inWindowReplyMillis <= windowCloseMillis) {
        inWindow++;
      }
    }
    assertTrue(inWindow >= 3, "at least 3 rungs can still make the vote window, got " + inWindow);
    // The ladder is bounded — a final rung exists (give-up, never unbounded retries).
    assertEquals(6, LeiosClosurePuller.RUNG_OFFSETS_MILLIS.length);
  }

  // ---------------------------------------------------------------------------------------------
  // Defer-then-pull
  // ---------------------------------------------------------------------------------------------

  @Test
  @Timeout(30)
  void offerWithinDeferSuppressesTheDial() throws Exception {
    DemoPoint p = point(1);
    LeiosRelayStore store = storeWithBody(p, List.of(new byte[] {1}));
    AtomicInteger dials = new AtomicInteger();
    try (LeiosClosurePuller puller =
        new LeiosClosurePuller(
            (pt, t) -> {
              dials.incrementAndGet();
              return true;
            },
            store,
            () -> true,
            300,
            new long[] {0},
            2)) {
      puller.ebOffered(p);
      Thread.sleep(50);
      puller.closureOffered(p); // the standing link takes over — the ladder must stand down
      Thread.sleep(600); // well past defer + rung 0
      assertEquals(0, dials.get(), "no throwaway connection when the offer arrives in the defer");
      assertEquals(0, puller.pendingCount(), "the deferred entry is released");
    }
  }

  @Test
  @Timeout(30)
  void withoutTheOfferTheLadderDials() throws Exception {
    DemoPoint p = point(2);
    LeiosRelayStore store = storeWithBody(p, List.of(new byte[] {2}));
    AtomicInteger dials = new AtomicInteger();
    try (LeiosClosurePuller puller =
        new LeiosClosurePuller(
            (pt, t) -> {
              dials.incrementAndGet();
              return true;
            },
            store,
            () -> true,
            100,
            new long[] {0, 200},
            2)) {
      puller.ebOffered(p);
      poll(() -> dials.get() == 1);
      poll(() -> puller.pendingCount() == 0);
      Thread.sleep(300);
      assertEquals(1, dials.get(), "an acquired closure stops the ladder");
    }
  }

  @Test
  @Timeout(30)
  void escalateSkipsTheDeferEntirely() throws Exception {
    DemoPoint p = point(3);
    LeiosRelayStore store = storeWithBody(p, List.of(new byte[] {3}));
    AtomicInteger dials = new AtomicInteger();
    try (LeiosClosurePuller puller =
        new LeiosClosurePuller(
            (pt, t) -> {
              dials.incrementAndGet();
              return true;
            },
            store,
            () -> true,
            60_000, // a defer that would out-wait the test — escalate must not use it
            new long[] {0},
            2)) {
      puller.escalate(p);
      poll(() -> dials.get() == 1);
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Ladder bounds
  // ---------------------------------------------------------------------------------------------

  @Test
  @Timeout(30)
  void givesUpAfterTheLadderIsExhausted() throws Exception {
    DemoPoint p = point(4);
    LeiosRelayStore store = storeWithBody(p, List.of(new byte[] {4}));
    AtomicInteger dials = new AtomicInteger();
    try (LeiosClosurePuller puller =
        new LeiosClosurePuller(
            (pt, t) -> {
              dials.incrementAndGet();
              return false; // upstream kills every attempt
            },
            store,
            () -> true,
            50,
            new long[] {0, 80, 160},
            2)) {
      puller.ebOffered(p);
      poll(() -> puller.pendingCount() == 0);
      assertEquals(3, dials.get(), "exactly one dial per rung");
      Thread.sleep(300);
      assertEquals(3, dials.get(), "no dials after give-up — never unbounded");
      assertFalse(store.hasTxs(p));
    }
  }

  @Test
  @Timeout(30)
  void everyRungIsToldWhichRungItIsSoSourcesCanRotate() throws Exception {
    // The multi-source fix (LeiosClosureSources.rotatingDialer) picks its peer by rung index. If
    // the puller kept calling the 2-arg Dialer, every rung would silently dial the SAME source
    // and adding peers would buy nothing — the exact single-source fault of 2026-08-25.
    DemoPoint p = point(9);
    LeiosRelayStore store = storeWithBody(p, List.of(new byte[] {9}));
    List<Integer> rungs = new java.util.concurrent.CopyOnWriteArrayList<>();
    try (LeiosClosurePuller puller =
        new LeiosClosurePuller(
            new LeiosClosurePuller.Dialer() {
              @Override
              public boolean pull(DemoPoint pt, long t) {
                throw new AssertionError("the puller must call the rung-aware overload");
              }

              @Override
              public boolean pull(DemoPoint pt, long t, int attempt) {
                rungs.add(attempt);
                return false;
              }
            },
            store,
            () -> true,
            50,
            new long[] {0, 80, 160},
            2)) {
      puller.ebOffered(p);
      poll(() -> puller.pendingCount() == 0);
      assertEquals(List.of(0, 1, 2), List.copyOf(rungs), "rung index, in order, one per rung");
    }
  }

  @Test
  @Timeout(30)
  void ladderStopsWhenTheClosureLandsElsewhere() throws Exception {
    DemoPoint p = point(5);
    List<byte[]> bodies = List.of(new byte[] {5});
    LeiosRelayStore store = storeWithBody(p, bodies);
    AtomicInteger dials = new AtomicInteger();
    try (LeiosClosurePuller puller =
        new LeiosClosurePuller(
            (pt, t) -> {
              dials.incrementAndGet();
              return false;
            },
            store,
            () -> true,
            50,
            new long[] {0, 400, 800},
            2)) {
      puller.ebOffered(p);
      poll(() -> dials.get() == 1);
      store.putTxs(p, bodies); // e.g. a late standing-link offer pull completed concurrently
      poll(() -> puller.pendingCount() == 0);
      assertEquals(1, dials.get(), "later rungs observe the held closure and stop");
    }
  }

  @Test
  @Timeout(30)
  void duplicateOffersScheduleOneLadder() throws Exception {
    DemoPoint p = point(6);
    LeiosRelayStore store = storeWithBody(p, List.of(new byte[] {6}));
    AtomicInteger dials = new AtomicInteger();
    try (LeiosClosurePuller puller =
        new LeiosClosurePuller(
            (pt, t) -> {
              dials.incrementAndGet();
              return true;
            },
            store,
            () -> true,
            100,
            new long[] {0},
            2)) {
      puller.ebOffered(p);
      puller.ebOffered(p); // a re-offer while pending must not double-schedule
      poll(() -> puller.pendingCount() == 0);
      Thread.sleep(200);
      assertEquals(1, dials.get());
    }
  }

  @Test
  @Timeout(30)
  void alreadyHeldClosureIsNotScheduled() throws Exception {
    DemoPoint p = point(7);
    List<byte[]> bodies = List.of(new byte[] {7});
    LeiosRelayStore store = storeWithBody(p, bodies);
    store.putTxs(p, bodies);
    AtomicInteger dials = new AtomicInteger();
    try (LeiosClosurePuller puller =
        new LeiosClosurePuller(
            (pt, t) -> {
              dials.incrementAndGet();
              return true;
            },
            store,
            () -> true,
            10,
            new long[] {0},
            2)) {
      puller.ebOffered(p);
      Thread.sleep(150);
      assertEquals(0, puller.pendingCount());
      assertEquals(0, dials.get(), "a held closure is never re-pulled");
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Concurrency bound
  // ---------------------------------------------------------------------------------------------

  @Test
  @Timeout(30)
  void burstRespectsTheConcurrencyBound() throws Exception {
    // Six EBs at once; every dial blocks until released. In-flight dials must never exceed the
    // configured bound, and the burst must drain (complete or bounded give-up) — no wedge.
    LeiosRelayStore store = new LeiosRelayStore();
    DemoPoint[] points = new DemoPoint[6];
    for (int i = 0; i < points.length; i++) {
      points[i] = point(10 + i);
      store.putEb(points[i], ebOver(List.of(new byte[] {(byte) (10 + i)})));
    }
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger inFlight = new AtomicInteger();
    AtomicInteger highWater = new AtomicInteger();
    try (LeiosClosurePuller puller =
        new LeiosClosurePuller(
            (pt, t) -> {
              int now = inFlight.incrementAndGet();
              highWater.accumulateAndGet(now, Math::max);
              try {
                release.await(5, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              } finally {
                inFlight.decrementAndGet();
              }
              return true;
            },
            store,
            () -> true,
            0,
            new long[] {0},
            2)) {
      for (DemoPoint p : points) {
        puller.escalate(p);
      }
      poll(() -> highWater.get() >= 2);
      Thread.sleep(200); // give over-bound dials a chance to (wrongly) start
      assertTrue(highWater.get() <= 2, "in-flight pulls exceeded the bound: " + highWater.get());
      release.countDown();
      poll(() -> puller.pendingCount() == 0); // the burst drains — no wedge
    }
  }

  @Test
  @Timeout(30)
  void escalateAfterHoldsTheFirstDialForTheGivenDefer() throws Exception {
    // An announcement is not a consumed offer, so the ladder must be allowed to wait for the EB to
    // exist. Measured on magic-164: first-dial SERVED is 0.3-12.8% at announce+0..1s and 76-91% at
    // +2..4s, and the curve holds across every source — reordering the ladder changed nothing.
    DemoPoint p = point(41);
    LeiosRelayStore store = storeWithBody(p, List.of(new byte[] {41}));
    AtomicInteger dials = new AtomicInteger();
    try (LeiosClosurePuller puller =
        new LeiosClosurePuller(
            (pt, t) -> {
              dials.incrementAndGet();
              return true;
            },
            store,
            () -> true,
            0,
            new long[] {0},
            2)) {
      puller.escalateAfter(p, 500);
      Thread.sleep(200);
      assertEquals(0, dials.get(), "the first dial must not fire inside the defer");
      Thread.sleep(700);
      assertEquals(1, dials.get(), "and must fire once the defer expires");
    }
  }

  @Test
  @Timeout(30)
  void escalateAfterZeroIsTheUndeferredEscalate() throws Exception {
    // The offer path keeps its immediate ladder: 0 must not silently acquire a delay.
    DemoPoint p = point(42);
    LeiosRelayStore store = storeWithBody(p, List.of(new byte[] {42}));
    AtomicInteger dials = new AtomicInteger();
    try (LeiosClosurePuller puller =
        new LeiosClosurePuller(
            (pt, t) -> {
              dials.incrementAndGet();
              return true;
            },
            store,
            () -> true,
            0,
            new long[] {0},
            2)) {
      puller.escalateAfter(p, 0);
      Thread.sleep(300);
      assertEquals(1, dials.get(), "defer 0 dials immediately, exactly like escalate()");
      // The defer comes from an operator-settable Long.getLong, so a negative must clamp to 0
      // rather than reach Thread.sleep and blow up the acquisition thread.
      DemoPoint q = point(43);
      puller.escalateAfter(q, -5000);
      Thread.sleep(300);
      assertEquals(2, dials.get(), "a negative defer clamps to 0 instead of throwing");
    }
  }

  // ---------------------------------------------------------------------------------------------
  // In-window policy — 2026-09-03 concurrent racing.
  //
  // The in-window rungs (+0/+1/+2 s) and the salvage rungs (+5/+15/+30 s) have different budgets,
  // so they get different SOURCE policies: in-window races every configured source at once (first
  // success wins, ~1 RTT), salvage keeps the cheap one-source-per-rung rotation because there is no
  // schedule left to protect once the vote window is gone. The puller owns the schedule, so the
  // puller is what picks — the Dialer contract itself stays rung-index only.
  // ---------------------------------------------------------------------------------------------

  /** Records the (rung, replyTimeoutNanos) each dial was made with. */
  private record Dial(int rung, long replyTimeoutNanos) {}

  private static LeiosClosurePuller.Dialer recording(List<Dial> into) {
    return new LeiosClosurePuller.Dialer() {
      @Override
      public boolean pull(DemoPoint pt, long t) {
        throw new AssertionError("the puller must call the rung-aware overload");
      }

      @Override
      public boolean pull(DemoPoint pt, long t, int attempt) {
        into.add(new Dial(attempt, t));
        return false;
      }
    };
  }

  @Test
  @Timeout(30)
  void inWindowRungsUseTheInWindowDialerAndSalvageRungsTheOther() throws Exception {
    DemoPoint p = point(50);
    LeiosRelayStore store = storeWithBody(p, List.of(new byte[] {50}));
    List<Dial> inWindow = new java.util.concurrent.CopyOnWriteArrayList<>();
    List<Dial> salvage = new java.util.concurrent.CopyOnWriteArrayList<>();

    // Offsets straddling the horizon exactly: 0 is in-window, IN_WINDOW_HORIZON_MILLIS is not.
    try (LeiosClosurePuller puller =
        new LeiosClosurePuller(
            recording(salvage),
            store,
            () -> true,
            0,
            new long[] {0, LeiosClosurePuller.IN_WINDOW_HORIZON_MILLIS},
            2,
            recording(inWindow))) {
      puller.escalate(p);
      poll(() -> puller.pendingCount() == 0);
    }

    assertEquals(
        List.of(new Dial(0, LeiosClosurePuller.IN_WINDOW_REPLY_TIMEOUT_NANOS)),
        List.copyOf(inWindow),
        "the in-window rung races, on the tight in-window reply budget");
    assertEquals(
        List.of(new Dial(1, LeiosClosurePuller.SALVAGE_REPLY_TIMEOUT_NANOS)),
        List.copyOf(salvage),
        "the salvage rung keeps the rotating dialer, on the salvage budget");
  }

  @Test
  @Timeout(30)
  void theSingleDialerConstructorStillDrivesEveryRung() throws Exception {
    // Requirement: no behaviour change for callers that never asked for racing.
    DemoPoint p = point(51);
    LeiosRelayStore store = storeWithBody(p, List.of(new byte[] {51}));
    List<Dial> dials = new java.util.concurrent.CopyOnWriteArrayList<>();

    try (LeiosClosurePuller puller =
        new LeiosClosurePuller(
            recording(dials),
            store,
            () -> true,
            0,
            new long[] {0, LeiosClosurePuller.IN_WINDOW_HORIZON_MILLIS},
            2)) {
      puller.escalate(p);
      poll(() -> puller.pendingCount() == 0);
    }

    assertEquals(
        List.of(
            new Dial(0, LeiosClosurePuller.IN_WINDOW_REPLY_TIMEOUT_NANOS),
            new Dial(1, LeiosClosurePuller.SALVAGE_REPLY_TIMEOUT_NANOS)),
        List.copyOf(dials),
        "one dialer drives every rung, exactly as before");
  }

  @Test
  @Timeout(30)
  void aNullInWindowDialerFallsBackToTheOneDialer() throws Exception {
    DemoPoint p = point(52);
    LeiosRelayStore store = storeWithBody(p, List.of(new byte[] {52}));
    List<Dial> dials = new java.util.concurrent.CopyOnWriteArrayList<>();

    try (LeiosClosurePuller puller =
        new LeiosClosurePuller(recording(dials), store, () -> true, 0, new long[] {0}, 2, null)) {
      puller.escalate(p);
      poll(() -> puller.pendingCount() == 0);
    }

    assertEquals(1, dials.size(), "a null in-window dialer is the single-dialer configuration");
  }

  // ---------------------------------------------------------------------------------------------
  // OFFER-DIRECTED acquisition: an offer is an EVENT, not something the next rung might poll for.
  // ---------------------------------------------------------------------------------------------

  private static final LeiosClosureSource OFFERER =
      new LeiosClosureSource("offerer.example", 3001, 164);

  /** Records every listener path, in order. */
  private static final class PathListener implements LeiosClosurePuller.AcquisitionListener {
    final List<String> paths = new java.util.concurrent.CopyOnWriteArrayList<>();

    @Override
    public void closureAcquired(DemoPoint point, String path) {
      paths.add(path);
    }
  }

  /** A puller whose ladder never dials, so only the directed path can produce an event. */
  private static LeiosClosurePuller quietLadder(LeiosRelayStore store) {
    return new LeiosClosurePuller(
        (pt, t) -> false, store, () -> true, 60_000, new long[] {60_000}, 2);
  }

  @Test
  @Timeout(30)
  void anUnarmedPullerIgnoresAnOfferDirectedDial() throws Exception {
    // Default-OFF: without armOfferGraph the offer graph does not exist and this is a no-op, so a
    // build that ships it cannot change behaviour until an operator arms it.
    DemoPoint p = point(60);
    LeiosRelayStore store = storeWithBody(p, List.of(new byte[] {60}));
    AtomicInteger dials = new AtomicInteger();
    PathListener listener = new PathListener();

    try (LeiosClosurePuller puller = quietLadder(store)) {
      puller.setListener(listener);
      puller.offerDirected(p, OFFERER);
      Thread.sleep(200);
      assertEquals(0, dials.get());
      assertEquals(List.of(), listener.paths);
    }
  }

  @Test
  @Timeout(30)
  void anOfferDirectedDialAsksExactlyThatPeerAndReportsIt() throws Exception {
    DemoPoint p = point(61);
    LeiosRelayStore store = storeWithBody(p, List.of(new byte[] {61}));
    List<LeiosClosureSource> asked = new java.util.concurrent.CopyOnWriteArrayList<>();
    PathListener listener = new PathListener();

    try (LeiosClosurePuller puller = quietLadder(store)) {
      puller.setListener(listener);
      puller.armOfferGraph(
          new LeiosOfferBook(),
          (pt, source, timeout) -> {
            asked.add(source);
            store.putTxs(pt, List.of(new byte[] {61})); // the dial landed the closure
            return true;
          });

      puller.offerDirected(p, OFFERER);
      poll(() -> !listener.paths.isEmpty());
    }

    assertEquals(List.of(OFFERER), asked, "the dial goes to the peer that volunteered, alone");
    assertEquals(List.of(LeiosClosurePuller.PATH_OFFER_DIRECTED), listener.paths);
  }

  @Test
  @Timeout(30)
  void anOfferForAClosureWeAlreadyHoldDialsNothing() throws Exception {
    DemoPoint p = point(62);
    LeiosRelayStore store = storeWithBody(p, List.of(new byte[] {62}));
    store.putTxs(p, List.of(new byte[] {62}));
    AtomicInteger dials = new AtomicInteger();

    try (LeiosClosurePuller puller = quietLadder(store)) {
      puller.armOfferGraph(
          new LeiosOfferBook(),
          (pt, source, timeout) -> {
            dials.incrementAndGet();
            return true;
          });

      puller.offerDirected(p, OFFERER);
      Thread.sleep(200);
    }

    assertEquals(0, dials.get(), "an offer for something we hold is information, not work");
  }

  @Test
  @Timeout(30)
  void thirteenOfferersForOnePointCostOneDial() throws Exception {
    // Every intake link offers the same EB within milliseconds. Without the per-point guard all
    // thirteen would queue on the pull permits behind a dial already fetching the same bytes.
    DemoPoint p = point(63);
    LeiosRelayStore store = storeWithBody(p, List.of(new byte[] {63}));
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger dials = new AtomicInteger();

    try (LeiosClosurePuller puller = quietLadder(store)) {
      puller.armOfferGraph(
          new LeiosOfferBook(),
          (pt, source, timeout) -> {
            dials.incrementAndGet();
            try {
              release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException stopped) {
              Thread.currentThread().interrupt();
            }
            return false;
          });

      puller.offerDirected(p, OFFERER);
      poll(() -> dials.get() == 1);
      for (int i = 0; i < 12; i++) {
        puller.offerDirected(p, new LeiosClosureSource("peer" + i + ".example", 3001, 164));
      }
      Thread.sleep(200);
      assertEquals(1, dials.get(), "one directed dial per point at a time");
      release.countDown();
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Rung LABELS: the blind fallback stays, but its yield must be readable separately.
  // ---------------------------------------------------------------------------------------------

  @Test
  @Timeout(30)
  void aBlindRungKeepsTheLadderLabel() throws Exception {
    DemoPoint p = point(64);
    LeiosRelayStore store = storeWithBody(p, List.of(new byte[] {64}));
    PathListener listener = new PathListener();

    try (LeiosClosurePuller puller =
        new LeiosClosurePuller((pt, t) -> true, store, () -> true, 0, new long[] {0}, 2)) {
      puller.setListener(listener);
      puller.armOfferGraph(new LeiosOfferBook(), null); // armed, but nobody offered this point
      puller.escalate(p);
      poll(() -> !listener.paths.isEmpty());
    }

    assertEquals(List.of(LeiosClosurePuller.PATH_LADDER_PREFIX + "0"), listener.paths);
  }

  @Test
  @Timeout(30)
  void anOfferInformedRungIsLabelledSeparately() throws Exception {
    DemoPoint p = point(65);
    LeiosRelayStore store = storeWithBody(p, List.of(new byte[] {65}));
    PathListener listener = new PathListener();
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordBody(p, OFFERER);

    try (LeiosClosurePuller puller =
        new LeiosClosurePuller((pt, t) -> true, store, () -> true, 0, new long[] {0}, 2)) {
      puller.setListener(listener);
      puller.armOfferGraph(book, null);
      puller.escalate(p);
      poll(() -> !listener.paths.isEmpty());
    }

    assertEquals(
        List.of(LeiosClosurePuller.PATH_OFFERED_PREFIX + "0"),
        listener.paths,
        "an offer-informed rung must be distinguishable from a blind one in the ledger");
  }
}
