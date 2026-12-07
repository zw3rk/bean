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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The closure fetch must not depend on ONE peer. On 2026-08-25 a single transient miss against the
 * sole {@code --target} upstream (EB 9db9c96f625f, cert slot 1581015) folded a CertRB BODY-ONLY,
 * diverged the ledger, and cost 59 consecutive orphaned forges plus a day of suspended voting.
 */
final class LeiosClosureSourcesTest {

  private static final DemoPoint POINT = new DemoPoint(1581003, new byte[] {1, 2, 3});

  private static final LeiosClosureSource A = new LeiosClosureSource("a.example", 3001, 164);
  private static final LeiosClosureSource B = new LeiosClosureSource("b.example", 3001, 164);
  private static final LeiosClosureSource C = new LeiosClosureSource("c.example", 3001, 164);

  /** Records every (source, attempt) dial and answers from a scripted set of winners. */
  private static final class RecordingFetcher implements LeiosClosureSources.SourceFetcher {
    final List<String> dialed = new ArrayList<>();
    final List<LeiosClosureSource> winners;

    RecordingFetcher(LeiosClosureSource... winners) {
      this.winners = List.of(winners);
    }

    @Override
    public boolean fetch(LeiosClosureSource source, DemoPoint point, long replyTimeoutNanos) {
      dialed.add(source.host());
      return winners.contains(source);
    }
  }

  @Test
  @DisplayName("(+) the primary is tried first and alone when it answers")
  void primaryFirstAndAloneOnSuccess() {
    RecordingFetcher fetcher = new RecordingFetcher(A);
    LeiosClosureSources sources = LeiosClosureSources.of(A, List.of(B, C));

    assertTrue(sources.sweep(POINT, 1_000, fetcher));
    assertEquals(List.of("a.example"), fetcher.dialed, "a healthy primary must not fan out");
  }

  @Test
  @DisplayName("(+) THE FIX: a failing primary falls back to the next source")
  void failingPrimaryFallsBackToTheNextSource() {
    RecordingFetcher fetcher = new RecordingFetcher(B);
    LeiosClosureSources sources = LeiosClosureSources.of(A, List.of(B, C));

    assertTrue(sources.sweep(POINT, 1_000, fetcher));
    assertEquals(
        List.of("a.example", "b.example"),
        fetcher.dialed,
        "the sweep stops at the first source that answers");
  }

  @Test
  @DisplayName("(-) the pre-fix behaviour: one source, one miss, no closure")
  void singleSourceMissStillGivesUp() {
    RecordingFetcher fetcher = new RecordingFetcher();
    LeiosClosureSources sources = LeiosClosureSources.of(A, List.of());

    assertFalse(sources.sweep(POINT, 1_000, fetcher));
    assertEquals(List.of("a.example"), fetcher.dialed);
  }

  @Test
  @DisplayName("(-) every source missing is still a miss, but every source was asked")
  void allSourcesMissing() {
    RecordingFetcher fetcher = new RecordingFetcher();
    LeiosClosureSources sources = LeiosClosureSources.of(A, List.of(B, C));

    assertFalse(sources.sweep(POINT, 1_000, fetcher));
    assertEquals(List.of("a.example", "b.example", "c.example"), fetcher.dialed);
  }

  @Test
  @DisplayName("(+) duplicates collapse — darwin-2 passes the same host as --target AND --peers")
  void duplicateSourcesAreCollapsed() {
    RecordingFetcher fetcher = new RecordingFetcher();
    LeiosClosureSources sources =
        LeiosClosureSources.of(A, List.of(A, B, new LeiosClosureSource("a.example", 3001, 164)));

    assertFalse(sources.sweep(POINT, 1_000, fetcher));
    assertEquals(
        List.of("a.example", "b.example"),
        fetcher.dialed,
        "the same endpoint is never dialed twice");
    assertEquals(2, sources.size());
  }

  @Test
  @DisplayName("(+) a fetcher that throws is a miss, not an aborted sweep")
  void throwingFetcherDoesNotAbortTheSweep() {
    List<String> dialed = new ArrayList<>();
    LeiosClosureSources.SourceFetcher exploding =
        (source, point, timeout) -> {
          dialed.add(source.host());
          if (source.equals(A)) {
            throw new IllegalStateException("upstream error-kill");
          }
          return source.equals(C);
        };

    assertTrue(LeiosClosureSources.of(A, List.of(B, C)).sweep(POINT, 1_000, exploding));
    assertEquals(List.of("a.example", "b.example", "c.example"), dialed);
  }

  @Test
  @DisplayName("(+) the ladder rotates one source per rung, so a rung's reply budget is honest")
  void ladderRotatesOneSourcePerRung() {
    RecordingFetcher fetcher = new RecordingFetcher();
    LeiosClosureSources sources = LeiosClosureSources.of(A, List.of(B, C));
    LeiosClosurePuller.Dialer dialer = sources.rotatingDialer(fetcher);

    for (int rung = 0; rung < 5; rung++) {
      dialer.pull(POINT, 1_000, rung);
    }

    // Rung n dials source n % 3 — never a serial sweep, which would blow the rung's 1.5 s window.
    assertEquals(
        List.of("a.example", "b.example", "c.example", "a.example", "b.example"), fetcher.dialed);
  }

  @Test
  @DisplayName("(+) the legacy 2-arg Dialer still routes to the primary (contract preserved)")
  void legacyTwoArgDialerRoutesToPrimary() {
    RecordingFetcher fetcher = new RecordingFetcher(A);
    LeiosClosurePuller.Dialer dialer =
        LeiosClosureSources.of(A, List.of(B)).rotatingDialer(fetcher);

    assertTrue(dialer.pull(POINT, 1_000));
    assertEquals(List.of("a.example"), fetcher.dialed);
  }

  @Test
  @DisplayName("(-) a null primary is a wiring bug, not a silent no-source fetcher")
  void nullPrimaryIsRejected() {
    assertThrows(NullPointerException.class, () -> LeiosClosureSources.of(null, List.of(A)));
  }

  @Test
  @DisplayName("(+) peerless: an empty ring misses without dialling, never throwing")
  void emptySourcesMissWithoutDialling() {
    LeiosClosureSources sources = LeiosClosureSources.of(List.of());
    assertEquals(0, sources.size());

    // Sweep: no sources, no dials, a miss.
    RecordingFetcher sweepFetcher = new RecordingFetcher(A);
    assertFalse(sources.sweep(POINT, 1_000, sweepFetcher));
    assertTrue(sweepFetcher.dialed.isEmpty(), "an empty ring must not dial");

    // Rotating dialer: floorMod(attempt, 0) would throw — it must return false instead.
    RecordingFetcher rotatingFetcher = new RecordingFetcher(A);
    LeiosClosurePuller.Dialer rotating = sources.rotatingDialer(rotatingFetcher);
    assertFalse(rotating.pull(POINT, 1_000));
    assertFalse(rotating.pull(POINT, 1_000, 3));
    assertTrue(rotatingFetcher.dialed.isEmpty(), "an empty ring must not dial");

    // Racing dialer: claiming a wave over zero sources would throw — false instead.
    AtomicInteger races = new AtomicInteger();
    LeiosClosurePuller.Dialer racing =
        sources.racingDialer(
            (source, point, timeout, connection) -> {
              races.incrementAndGet();
              return ClosureFetchOutcome.FETCH_FAILED;
            },
            LeiosClosureSources.AttemptObserver.NONE,
            4);
    assertFalse(racing.pull(POINT, 1_000));
    assertFalse(racing.pull(POINT, 1_000, 2));
    assertEquals(0, races.get(), "an empty ring must not dial");
  }

  // ---------------------------------------------------------------------------------------------
  // 2026-08-30 self-diagnosing fetch: the outcome sweep reports WHO was dialled and HOW it went
  // ---------------------------------------------------------------------------------------------

  /** One observed attempt, flattened for assertion. */
  private record Seen(String host, ClosureFetchOutcome outcome, long elapsedMillis) {}

  private static LeiosClosureSources.AttemptObserver observing(List<Seen> into) {
    return (source, point, outcome, elapsedMillis) ->
        into.add(new Seen(source.host(), outcome, elapsedMillis));
  }

  @Test
  @DisplayName("(+) the outcome sweep tells the observer every dial: source, outcome, elapsed")
  void outcomeSweepReportsEveryDial() {
    List<Seen> seen = new ArrayList<>();
    LeiosClosureSources sources = LeiosClosureSources.of(A, List.of(B, C));

    boolean held =
        sources.sweep(
            POINT,
            1_000,
            (source, point, timeout) ->
                source.equals(B) ? ClosureFetchOutcome.SERVED : ClosureFetchOutcome.CONNECT_FAILED,
            observing(seen));

    assertTrue(held, "the sweep still stops at the first source that answers");
    assertEquals(2, seen.size(), "one record per dial, and NO dial after the success");
    assertEquals("a.example", seen.get(0).host());
    assertEquals(ClosureFetchOutcome.CONNECT_FAILED, seen.get(0).outcome());
    assertEquals("b.example", seen.get(1).host());
    assertEquals(ClosureFetchOutcome.SERVED, seen.get(1).outcome());
    assertTrue(seen.stream().allMatch(s -> s.elapsedMillis() >= 0), "elapsed is measured");
  }

  @Test
  @DisplayName("(-) every source failing differently is still a miss — with every failure named")
  void outcomeSweepNamesEachFailureMode() {
    List<Seen> seen = new ArrayList<>();
    LeiosClosureSources sources = LeiosClosureSources.of(A, List.of(B, C));

    boolean held =
        sources.sweep(
            POINT,
            1_000,
            (source, point, timeout) -> {
              if (source.equals(A)) {
                return ClosureFetchOutcome.CONNECT_FAILED;
              }
              if (source.equals(B)) {
                return ClosureFetchOutcome.NO_EB_REPLY;
              }
              return ClosureFetchOutcome.CLOSURE_INCOMPLETE;
            },
            observing(seen));

    assertFalse(held);
    assertEquals(
        List.of(
            ClosureFetchOutcome.CONNECT_FAILED,
            ClosureFetchOutcome.NO_EB_REPLY,
            ClosureFetchOutcome.CLOSURE_INCOMPLETE),
        seen.stream().map(Seen::outcome).toList(),
        "the three competing incident explanations stay distinguishable per source");
  }

  @Test
  @DisplayName("(-) an outcome fetcher that throws (or returns null) is FETCH_FAILED, not an abort")
  void outcomeSweepContainsContractViolations() {
    List<Seen> seen = new ArrayList<>();
    LeiosClosureSources sources = LeiosClosureSources.of(A, List.of(B, C));

    boolean held =
        sources.sweep(
            POINT,
            1_000,
            (source, point, timeout) -> {
              if (source.equals(A)) {
                throw new IllegalStateException("upstream error-kill");
              }
              if (source.equals(B)) {
                return null; // contract violation — must be contained too
              }
              return ClosureFetchOutcome.SERVED;
            },
            observing(seen));

    assertTrue(held, "the throwing/null sources must not cost C its turn");
    assertEquals(
        List.of(
            ClosureFetchOutcome.FETCH_FAILED,
            ClosureFetchOutcome.FETCH_FAILED,
            ClosureFetchOutcome.SERVED),
        seen.stream().map(Seen::outcome).toList());
  }

  @Test
  @DisplayName("(+) the rotating dialer reports each rung's outcome to the observer")
  void rotatingDialerReportsOutcomePerAttempt() {
    List<Seen> seen = new ArrayList<>();
    LeiosClosureSources sources = LeiosClosureSources.of(A, List.of(B, C));
    LeiosClosurePuller.Dialer dialer =
        sources.rotatingDialer(
            (source, point, timeout) ->
                source.equals(A) ? ClosureFetchOutcome.CONNECT_FAILED : ClosureFetchOutcome.SERVED,
            observing(seen));

    assertFalse(dialer.pull(POINT, 1_000, 0), "rung 0 dials A, which misses");
    assertTrue(dialer.pull(POINT, 1_000, 1), "rung 1 dials B, which serves");

    assertEquals(2, seen.size(), "one record per rung dial");
    assertEquals("a.example", seen.get(0).host());
    assertEquals(ClosureFetchOutcome.CONNECT_FAILED, seen.get(0).outcome());
    assertEquals("b.example", seen.get(1).host());
    assertEquals(ClosureFetchOutcome.SERVED, seen.get(1).outcome());
    assertTrue(seen.stream().allMatch(s -> s.elapsedMillis() >= 0), "elapsed is measured");
  }

  @Test
  @DisplayName("(-) an observer that throws must not break the rotating dialer's dial")
  void rotatingDialerContainsAThrowingObserver() {
    LeiosClosureSources sources = LeiosClosureSources.of(A, List.of(B));
    LeiosClosurePuller.Dialer dialer =
        sources.rotatingDialer(
            (source, point, timeout) -> ClosureFetchOutcome.SERVED,
            (source, point, outcome, elapsedMillis) -> {
              throw new IllegalStateException("observability must never cost the dial");
            });

    assertTrue(dialer.pull(POINT, 1_000, 0), "the observer is diagnostics, not control flow");
  }

  @Test
  @DisplayName("(-) a throwing observer never costs the fetch its remaining sources")
  void throwingObserverIsContained() {
    List<String> dialed = new ArrayList<>();
    LeiosClosureSources sources = LeiosClosureSources.of(A, List.of(B));

    boolean held =
        sources.sweep(
            POINT,
            1_000,
            (source, point, timeout) -> {
              dialed.add(source.host());
              return source.equals(B)
                  ? ClosureFetchOutcome.SERVED
                  : ClosureFetchOutcome.CONNECT_FAILED;
            },
            (source, point, outcome, elapsedMillis) -> {
              throw new IllegalStateException("observability must never cost the fold");
            });

    assertTrue(held, "the observer is diagnostics, not control flow");
    assertEquals(List.of("a.example", "b.example"), dialed);
  }

  // ---------------------------------------------------------------------------------------------
  // 2026-09-03 CONCURRENT RACING — every in-window rung asks EVERY source at once, first success
  // wins.
  //
  // Measured on the magic-164 producer: 12.3% of votable RBs were lost to
  // NO_CLOSURE_LADDER_EXHAUSTED and seen2closure sat at a p50 of ~2650 ms against a 4000 ms vote
  // window, because only the three rungs inside the horizon (+0/+1/+2 s) ever fire — so 3 of the
  // operator's 12 configured sources were asked before the window closed. The one-source-per-rung
  // rule was justified against a SERIAL sweep (N x 1.5 s eats the next rung's slot); a concurrent
  // fan-out costs ~1 RTT, so that justification does not reach racing.
  // ---------------------------------------------------------------------------------------------

  /** A rung budget long enough that a healthy fake never trips it. */
  private static final long WAVE_BUDGET_NANOS = 2_000_000_000L;

  private static LeiosClosureSource src(int i) {
    return new LeiosClosureSource("s" + i + ".example", 3001, 164);
  }

  /** A ring of {@code n} distinct sources — {@code s0} primary, {@code s1..} extras. */
  private static LeiosClosureSources ring(int n) {
    List<LeiosClosureSource> extras = new ArrayList<>();
    for (int i = 1; i < n; i++) {
      extras.add(src(i));
    }
    return LeiosClosureSources.of(src(0), extras);
  }

  /** Park until cancelled (interrupt) or the backstop expires; reports which one happened. */
  private static boolean parked(CountDownLatch release) {
    try {
      return release.await(20, TimeUnit.SECONDS);
    } catch (InterruptedException cancelled) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  private static void poll(BooleanSupplier done, String what) throws InterruptedException {
    for (int i = 0; i < 400 && !done.getAsBoolean(); i++) {
      Thread.sleep(25);
    }
    assertTrue(done.getAsBoolean(), what);
  }

  /** A connection handle that counts its own close — the socket-leak proof. */
  private static final class FakeConnection implements AutoCloseable {
    final AtomicInteger closes = new AtomicInteger();

    @Override
    public void close() {
      closes.incrementAndGet();
    }
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) a source that answered EB_ABSENT is RE-DIALLED on the next rung")
  void absentSourcesAreRetriedNotAbandoned() {
    // The failure this closes, measured live: 148 distinct (EB, peer) absent answers produced
    // ZERO re-dials that later served, because the ring rotation moved every rung onto fresh
    // peers. An absent answer means "not yet" and expires within a second; the peer that just
    // said no is the one whose answer is most likely to have changed.
    // Two rungs through ONE dialer, so the absent memory carries between them.
    Set<LeiosClosureSource> first = ConcurrentHashMap.newKeySet();
    Set<LeiosClosureSource> second = ConcurrentHashMap.newKeySet();
    var recording =
        ring(8)
            .racingDialer(
                (source, point, timeout, connection) -> ClosureFetchOutcome.EB_ABSENT,
                (source, point, outcome, elapsedMillis) ->
                    (first.size() < 4 ? first : second).add(source),
                4);
    recording.pull(POINT, WAVE_BUDGET_NANOS, 0);
    recording.pull(POINT, WAVE_BUDGET_NANOS, 1);

    assertEquals(4, first.size(), "rung 0 dials a full wave");
    assertFalse(second.isEmpty(), "rung 1 must dial something");
    long retried = second.stream().filter(first::contains).count();
    assertTrue(
        retried > 0,
        "rung 1 must RE-DIAL at least one source that answered absent; it dialled "
            + second
            + " after "
            + first);
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) the wave still reaches fresh sources — re-dials must not crowd them out")
  void redialDoesNotStarveFreshSources() {
    // Half the wave is reserved for sources this EB has never asked. A peer that already holds
    // the EB can only be found by asking it, so spending the whole wave on known-absent peers
    // would trade one blind spot for another.
    Set<LeiosClosureSource> first = ConcurrentHashMap.newKeySet();
    Set<LeiosClosureSource> second = ConcurrentHashMap.newKeySet();
    var dialer =
        ring(8)
            .racingDialer(
                (source, point, timeout, connection) -> ClosureFetchOutcome.EB_ABSENT,
                (source, point, outcome, elapsedMillis) ->
                    (first.size() < 4 ? first : second).add(source),
                4);
    dialer.pull(POINT, WAVE_BUDGET_NANOS, 0);
    dialer.pull(POINT, WAVE_BUDGET_NANOS, 1);

    long fresh = second.stream().filter(x -> !first.contains(x)).count();
    assertTrue(fresh > 0, "rung 1 must include sources never asked for this EB; got " + second);
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) THE FIX: the race returns at the FIRST success, not at the slowest source")
  void raceReturnsAtTheFirstSuccess() {
    CountDownLatch neverReleased = new CountDownLatch(1);

    long startNanos = System.nanoTime();
    boolean held =
        ring(3)
            .racingDialer(
                (source, point, timeout, connection) -> {
                  if (source.equals(src(1))) {
                    return ClosureFetchOutcome.SERVED;
                  }
                  parked(neverReleased); // the slow / dead sources
                  return ClosureFetchOutcome.NO_EB_REPLY;
                },
                LeiosClosureSources.AttemptObserver.NONE,
                3)
            .pull(POINT, WAVE_BUDGET_NANOS, 0);
    long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;

    assertTrue(held, "one source served, so the rung held the closure");
    assertTrue(
        elapsedMillis < 5_000,
        "the race must not wait out the losers; it took " + elapsedMillis + " ms");
    neverReleased.countDown();
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) losers are cancelled: connections closed, threads ended, nothing leaked")
  void losersAreCancelledAndTheirConnectionsClosed() throws Exception {
    CountDownLatch neverReleased = new CountDownLatch(1);
    Map<LeiosClosureSource, FakeConnection> connections = new ConcurrentHashMap<>();
    AtomicInteger finished = new AtomicInteger();

    boolean held =
        ring(12)
            .racingDialer(
                (source, point, timeout, connection) -> {
                  FakeConnection c = new FakeConnection();
                  connections.put(source, c);
                  connection.accept(c); // the live socket, published for teardown
                  try {
                    if (source.equals(src(7))) {
                      return ClosureFetchOutcome.SERVED;
                    }
                    return parked(neverReleased)
                        ? ClosureFetchOutcome.NO_EB_REPLY
                        : ClosureFetchOutcome.FETCH_FAILED;
                  } finally {
                    finished.incrementAndGet();
                  }
                },
                LeiosClosureSources.AttemptObserver.NONE,
                12)
            .pull(POINT, WAVE_BUDGET_NANOS, 0);

    assertTrue(held);
    poll(() -> finished.get() == 12, "every racing dial must end — no leaked thread");
    poll(
        () ->
            connections.entrySet().stream()
                .filter(e -> !e.getKey().equals(src(7)))
                .allMatch(e -> e.getValue().closes.get() >= 1),
        "every loser's connection must be closed at once, not left to time out");
    assertEquals(1, neverReleased.getCount(), "the losers ended by cancellation, not by release");
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) bounded concurrency: a wave never dials more than the configured width")
  void raceWidthBoundsTheFanOut() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger inFlight = new AtomicInteger();
    AtomicInteger highWater = new AtomicInteger();

    LeiosClosurePuller.Dialer dialer =
        ring(12)
            .racingDialer(
                (source, point, timeout, connection) -> {
                  highWater.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                  try {
                    parked(release);
                  } finally {
                    inFlight.decrementAndGet();
                  }
                  return ClosureFetchOutcome.NO_EB_REPLY;
                },
                LeiosClosureSources.AttemptObserver.NONE,
                4);

    Thread rung = Thread.ofVirtual().start(() -> dialer.pull(POINT, WAVE_BUDGET_NANOS, 0));
    poll(() -> highWater.get() >= 4, "the wave must actually fan out");
    Thread.sleep(200); // give an over-wide wave the chance to (wrongly) grow
    assertTrue(highWater.get() <= 4, "the wave exceeded its width: " + highWater.get());
    release.countDown();
    rung.join();
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) a source with a dial in flight is skipped while a free source remains")
  void aBusySourceIsSkippedForAFreeOne() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    List<String> dialed = new CopyOnWriteArrayList<>();

    LeiosClosurePuller.Dialer dialer =
        ring(4)
            .racingDialer(
                (source, point, timeout, connection) -> {
                  dialed.add(source.host());
                  parked(release);
                  return ClosureFetchOutcome.NO_EB_REPLY;
                },
                LeiosClosureSources.AttemptObserver.NONE,
                2);

    // Rung 0's wave parks on s0/s1 and its 100 ms budget expires, so the rung returns while its
    // dials are still in flight.
    Thread rung0 = Thread.ofVirtual().start(() -> dialer.pull(POINT, 100_000_000L, 0));
    poll(() -> dialed.size() == 2, "rung 0 races two");
    // Rung 1 must take the FREE pair, never a second socket against a peer already being dialled.
    assertFalse(dialer.pull(POINT, 100_000_000L, 1));
    poll(() -> dialed.size() == 4, "rung 1 races the other two");
    assertEquals(4, Set.copyOf(dialed).size(), "no source dialled twice at once: " + dialed);
    release.countDown();
    rung0.join();
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) a fully saturated ring still makes the rung's one nominal dial")
  void aSaturatedRingStillDialsOnce() throws Exception {
    // Racing must never dial LESS than the one-source-per-rung ladder it replaces: dialling is
    // monotone in TIME (0.3-12.8% SERVED at announce+0..1 s vs 76-91% at +2..4 s), so a rung that
    // sat out because earlier sockets were still winding down would be a regression.
    CountDownLatch release = new CountDownLatch(1);
    List<String> dialed = new CopyOnWriteArrayList<>();

    LeiosClosurePuller.Dialer dialer =
        ring(3)
            .racingDialer(
                (source, point, timeout, connection) -> {
                  dialed.add(source.host());
                  parked(release);
                  return ClosureFetchOutcome.NO_EB_REPLY;
                },
                LeiosClosureSources.AttemptObserver.NONE,
                3);

    Thread rung0 = Thread.ofVirtual().start(() -> dialer.pull(POINT, 100_000_000L, 0));
    poll(() -> dialed.size() == 3, "rung 0 races all three");
    assertFalse(dialer.pull(POINT, 100_000_000L, 1));
    poll(() -> dialed.size() == 4, "the saturated rung still dials its nominal source");
    assertEquals(
        List.of("s0.example", "s0.example", "s1.example", "s2.example"),
        dialed.stream().sorted().toList(),
        "exactly ONE fallback dial, on the rung's nominal source: " + dialed);
    release.countDown();
    rung0.join();
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) a throwing source and a hanging source cannot poison another's success")
  void aFailingSourceDoesNotPoisonTheRace() {
    CountDownLatch neverReleased = new CountDownLatch(1);

    boolean held =
        ring(3)
            .racingDialer(
                (source, point, timeout, connection) -> {
                  if (source.equals(src(0))) {
                    throw new IllegalStateException("upstream error-kill");
                  }
                  if (source.equals(src(1))) {
                    parked(neverReleased);
                    return null; // contract violation on top of the hang
                  }
                  return ClosureFetchOutcome.SERVED;
                },
                LeiosClosureSources.AttemptObserver.NONE,
                3)
            .pull(POINT, WAVE_BUDGET_NANOS, 0);

    assertTrue(held, "the third source's success must still be observed");
    neverReleased.countDown();
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) the AttemptObserver still sees EVERY dialled source — losers included")
  void everyRacedSourceIsReported() throws Exception {
    List<Seen> seen = new CopyOnWriteArrayList<>();
    CountDownLatch neverReleased = new CountDownLatch(1);

    boolean held =
        ring(4)
            .racingDialer(
                (source, point, timeout, connection) -> {
                  if (source.equals(src(2))) {
                    return ClosureFetchOutcome.SERVED;
                  }
                  parked(neverReleased);
                  return ClosureFetchOutcome.NO_EB_REPLY;
                },
                observing(seen),
                4)
            .pull(POINT, WAVE_BUDGET_NANOS, 0);

    assertTrue(held);
    poll(() -> seen.size() == 4, "the incident-review seam must not lose the losers");
    assertEquals(
        1,
        seen.stream().filter(s -> s.outcome() == ClosureFetchOutcome.SERVED).count(),
        "exactly one winner: " + seen);
    assertEquals(
        3,
        seen.stream().filter(s -> s.outcome() == ClosureFetchOutcome.RACE_ABANDONED).count(),
        "a loser WE tore down is RACE_ABANDONED, never a peer failure we invented: " + seen);
    assertTrue(seen.stream().allMatch(s -> s.elapsedMillis() >= 0), "elapsed is measured");
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) a loser that failed on its own merits keeps its real outcome")
  void anHonestFailureKeepsItsOutcome() throws Exception {
    List<Seen> seen = new CopyOnWriteArrayList<>();
    CountDownLatch loserSettled = new CountDownLatch(1);

    boolean held =
        ring(2)
            .racingDialer(
                (source, point, timeout, connection) -> {
                  if (source.equals(src(0))) {
                    loserSettled.countDown();
                    return ClosureFetchOutcome.CONNECT_FAILED; // fails on its own, before the win
                  }
                  parked(loserSettled); // the winner answers only after the loser has settled
                  return ClosureFetchOutcome.SERVED;
                },
                observing(seen),
                2)
            .pull(POINT, WAVE_BUDGET_NANOS, 0);

    assertTrue(held);
    poll(() -> seen.size() == 2, "both dials reported");
    assertTrue(
        seen.stream().anyMatch(s -> s.outcome() == ClosureFetchOutcome.CONNECT_FAILED),
        "a source that genuinely failed must not be relabelled: " + seen);
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) duplicates collapse — the same host is never raced against itself")
  void raceCollapsesDuplicateSources() {
    // Exactly the magic-164 producer's configuration: the same host as --target AND --peers.
    LeiosClosureSources sources =
        LeiosClosureSources.of(A, List.of(A, B, new LeiosClosureSource("a.example", 3001, 164)));
    List<String> dialed = new CopyOnWriteArrayList<>();

    assertFalse(
        sources
            .racingDialer(
                (source, point, timeout, connection) -> {
                  dialed.add(source.host());
                  return ClosureFetchOutcome.NO_EB_REPLY;
                },
                LeiosClosureSources.AttemptObserver.NONE,
                8)
            .pull(POINT, WAVE_BUDGET_NANOS, 0));

    assertEquals(
        List.of("a.example", "b.example"),
        dialed.stream().sorted().toList(),
        "the same endpoint is never dialled twice: " + dialed);
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) successive rungs rotate the wave, so all 12 sources are reached in-window")
  void wavesRotateAcrossRungs() {
    List<String> dialed = new CopyOnWriteArrayList<>();
    LeiosClosurePuller.Dialer dialer =
        ring(12)
            .racingDialer(
                (source, point, timeout, connection) -> {
                  dialed.add(source.host());
                  return ClosureFetchOutcome.NO_EB_REPLY;
                },
                LeiosClosureSources.AttemptObserver.NONE,
                4);

    // The three IN-WINDOW rungs (+0/+1/+2 s). Before racing these asked 3 of the 12 sources.
    for (int rung = 0; rung < 3; rung++) {
      assertFalse(dialer.pull(POINT, WAVE_BUDGET_NANOS, rung));
    }

    assertEquals(12, dialed.size(), "4 wide x 3 in-window rungs = 12 dials");
    assertEquals(12, Set.copyOf(dialed).size(), "every configured source asked exactly once");
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) every source missing is still a miss — and every source was asked")
  void raceWithNoWinnerIsAMiss() {
    List<String> dialed = new CopyOnWriteArrayList<>();

    assertFalse(
        ring(5)
            .racingDialer(
                (source, point, timeout, connection) -> {
                  dialed.add(source.host());
                  return ClosureFetchOutcome.NO_EB_REPLY;
                },
                LeiosClosureSources.AttemptObserver.NONE,
                5)
            .pull(POINT, WAVE_BUDGET_NANOS, 0));

    assertEquals(5, dialed.size());
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) a wave of hung sources ends at the rung's reply budget, not at their timeout")
  void raceStopsWaitingAtTheRungBudget() {
    CountDownLatch neverReleased = new CountDownLatch(1);

    long startNanos = System.nanoTime();
    assertFalse(
        ring(3)
            .racingDialer(
                (source, point, timeout, connection) -> {
                  parked(neverReleased);
                  return ClosureFetchOutcome.NO_EB_REPLY;
                },
                LeiosClosureSources.AttemptObserver.NONE,
                3)
            .pull(POINT, 200_000_000L, 0));
    long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;

    assertTrue(
        elapsedMillis < 5_000,
        "a hung wave must not eat the next rung's slot; it took " + elapsedMillis + " ms");
    neverReleased.countDown();
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) an observer that throws must not break the race")
  void raceContainsAThrowingObserver() {
    assertTrue(
        ring(3)
            .racingDialer(
                (source, point, timeout, connection) -> ClosureFetchOutcome.SERVED,
                (source, point, outcome, elapsedMillis) -> {
                  throw new IllegalStateException("observability must never cost the dial");
                },
                3)
            .pull(POINT, WAVE_BUDGET_NANOS, 0));
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) one configured source still races correctly — a degenerate wave of one")
  void singleSourceRaceStillWorks() {
    List<String> dialed = new CopyOnWriteArrayList<>();
    assertTrue(
        LeiosClosureSources.single(A)
            .racingDialer(
                (source, point, timeout, connection) -> {
                  dialed.add(source.host());
                  return ClosureFetchOutcome.SERVED;
                },
                LeiosClosureSources.AttemptObserver.NONE,
                4)
            .pull(POINT, WAVE_BUDGET_NANOS, 0));
    assertEquals(List.of("a.example"), dialed);
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) the legacy 2-arg Dialer form races the lead wave (rung 0)")
  void raceLegacyTwoArgFormRacesTheLeadWave() {
    List<String> dialed = new CopyOnWriteArrayList<>();
    assertFalse(
        ring(6)
            .racingDialer(
                (source, point, timeout, connection) -> {
                  dialed.add(source.host());
                  return ClosureFetchOutcome.NO_EB_REPLY;
                },
                LeiosClosureSources.AttemptObserver.NONE,
                2)
            .pull(POINT, WAVE_BUDGET_NANOS));
    assertEquals(List.of("s0.example", "s1.example"), dialed.stream().sorted().toList());
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) a plain OutcomeSourceFetcher adapts into the race unchanged")
  void plainFetcherAdaptsIntoTheRace() {
    assertTrue(
        ring(2)
            .racingDialer(
                LeiosClosureSources.RacingSourceFetcher.of(
                    (source, point, timeout) -> ClosureFetchOutcome.SERVED),
                LeiosClosureSources.AttemptObserver.NONE,
                2)
            .pull(POINT, WAVE_BUDGET_NANOS, 0));
  }

  // -------------------------------------------------------------------------------------------
  // The OFFER TERM: rank peers that told us they hold this EB ahead of the two blind halves.
  // -------------------------------------------------------------------------------------------

  /** Dial every source of a {@code ring(n)} rung and report which hosts it asked. */
  private static List<String> waveOf(
      LeiosClosureSources sources, int width, int rung, LeiosOfferBook book) {
    List<String> dialed = new CopyOnWriteArrayList<>();
    sources
        .racingDialer(
            (source, point, timeout, connection) -> {
              dialed.add(source.host());
              return ClosureFetchOutcome.NO_EB_REPLY;
            },
            LeiosClosureSources.AttemptObserver.NONE,
            width,
            book)
        .pull(POINT, WAVE_BUDGET_NANOS, rung);
    return dialed.stream().sorted().toList();
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) AN EMPTY BOOK REPRODUCES TODAY'S WAVE — the rollback, pinned")
  void anEmptyBookComposesExactlyTheOldWave() {
    // This is the property the whole feature has to satisfy before it can ship: with no offer
    // information, wave composition must be indistinguishable from the pre-offer-graph dialer.
    for (int rung = 0; rung < 3; rung++) {
      List<String> withoutBook = waveOf(ring(12), 4, rung, null);
      List<String> withEmptyBook = waveOf(ring(12), 4, rung, new LeiosOfferBook());
      assertEquals(withoutBook, withEmptyBook, "rung " + rung + " must compose identically");
    }
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) THE FIX: the wave leads with the peers that OFFERED this EB's closure")
  void closureOfferersLeadTheWave() {
    // Rung 0's blind window is s0..s3. An offer from s9 is evidence about s9 and THIS EB — the
    // ring position it happens to occupy is not evidence about anything.
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(POINT, src(9));

    List<String> dialed = waveOf(ring(12), 4, 0, book);

    assertTrue(dialed.contains("s9.example"), "the offerer must be dialled; wave was " + dialed);
    assertEquals(4, dialed.size(), "the wave is still exactly `width` wide");
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) closure-offerers rank ahead of body-offerers, which rank ahead of the halves")
  void closureOfferersOutrankBodyOfferers() {
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordBody(POINT, src(8));
    book.recordClosure(POINT, src(9));

    // Width 1: only the single best-ranked source gets the slot.
    List<String> dialed = waveOf(ring(12), 1, 0, book);

    assertEquals(
        List.of("s9.example"),
        dialed,
        "announced closure completeness beats a bare body offer, which beats a blind guess");
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) a body-offerer still outranks the blind halves when nobody offered a closure")
  void bodyOfferersOutrankTheBlindHalves() {
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordBody(POINT, src(8));

    assertEquals(List.of("s8.example"), waveOf(ring(12), 1, 0, book));
  }

  // -------------------------------------------------------------------------------------------
  // OFFER-EXCLUSIVE: once a peer has told us it holds the CLOSURE, the other twelve dials are
  // pure contention. Measured on magic-164 (2026-09-04): EB_ABSENT 7083 against SERVED 845, i.e.
  // 8.4 wasted dials per useful one, all competing for the same sockets as the dial that answers.
  // -------------------------------------------------------------------------------------------

  private static List<String> waveOfExclusive(
      LeiosClosureSources sources, int width, int rung, LeiosOfferBook book) {
    String prop = "cardano.bean.leios.closure.offerExclusive";
    String prior = System.getProperty(prop);
    System.setProperty(prop, "true");
    try {
      return waveOf(sources, width, rung, book);
    } finally {
      if (prior == null) {
        System.clearProperty(prop);
      } else {
        System.setProperty(prop, prior);
      }
    }
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) THE FIX: a closure offer collapses the wave to that peer alone")
  void offerExclusiveDialsOnlyTheClosureOfferer() {
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(POINT, src(9));

    assertEquals(
        List.of("s9.example"),
        waveOfExclusive(ring(12), 4, 0, book),
        "a peer that announced closure completeness makes the blind dials pure contention");
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) a BODY offer is the weaker signal and must NOT collapse the wave")
  void offerExclusiveKeepsTheBlindHalvesForABareBodyOffer() {
    // BlockOffer says the body was inserted; the closure may still be assembling. That is not the
    // guarantee BlockTxsOffer carries, so it does not earn the right to stand alone.
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordBody(POINT, src(8));

    List<String> dialed = waveOfExclusive(ring(12), 4, 0, book);

    assertTrue(dialed.contains("s8.example"), "the body-offerer still leads; wave was " + dialed);
    assertEquals(4, dialed.size(), "but the wave stays full width: " + dialed);
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) with nobody offering, offer-exclusive is inert — same wave as without it")
  void offerExclusiveIsInertWithoutAnyOffer() {
    for (int rung = 0; rung < 3; rung++) {
      assertEquals(
          waveOf(ring(12), 4, rung, new LeiosOfferBook()),
          waveOfExclusive(ring(12), 4, rung, new LeiosOfferBook()),
          "rung " + rung + ": no offer means nothing to be exclusive about");
    }
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) OFF by default — this narrows live fetch traffic, so it stays opt-in")
  void offerExclusiveIsOffByDefault() {
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(POINT, src(9));

    assertEquals(
        4, waveOf(ring(12), 4, 0, book).size(), "unset property must reproduce today's full wave");
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) offer-exclusive dials EVERY closure offerer, not just the first")
  void offerExclusiveDialsAllClosureOfferers() {
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(POINT, src(9));
    book.recordClosure(POINT, src(10));

    assertEquals(
        List.of("s10.example", "s9.example"),
        waveOfExclusive(ring(12), 4, 0, book),
        "two peers hold it; ask both, and still nobody else");
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) an offerer already in flight must not leave the rung dialling nothing")
  void offerExclusiveNeverDialsNothing() {
    // The one-dial-per-source rule can consume the only offerer on a concurrent rung. Returning an
    // empty wave there would be strictly worse than the ladder this replaces, so the saturation
    // fallback still has to fire.
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(POINT, src(0));
    LeiosClosureSources sources = ring(1); // the single source IS the offerer

    assertEquals(
        List.of("s0.example"),
        waveOfExclusive(sources, 4, 0, book),
        "a one-source ring still dials that source");
  }

  // -------------------------------------------------------------------------------------------
  // OFFER-ONLY: never dial a peer that has not told us it holds this EB. Measured on magic-164
  // (2026-09-05): 15 of 17 points DO get a closure offer (offer-book closure-pts=15 pts=17), but
  // rung 0 fires off the header announce before the offer lands, so we blind-dial anyway --
  // 1334 dials across 147 EBs, EB_ABSENT 1023 against SERVED 135. Waiting for the SIGNAL beats
  // both blind dialling and the fixed announceDeferMillis wait that was tried and falsified.
  // -------------------------------------------------------------------------------------------

  private static List<String> waveOfOfferOnly(
      LeiosClosureSources sources, int width, int rung, LeiosOfferBook book) {
    String prop = "cardano.bean.leios.closure.offerOnly";
    String prior = System.getProperty(prop);
    System.setProperty(prop, "true");
    try {
      return waveOf(sources, width, rung, book);
    } finally {
      if (prior == null) {
        System.clearProperty(prop);
      } else {
        System.setProperty(prop, prior);
      }
    }
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) THE FIX: with nobody offering, offer-only dials NOTHING — it waits")
  void offerOnlyDialsNothingWithoutAnOffer() {
    assertEquals(
        List.of(),
        waveOfOfferOnly(ring(12), 4, 0, new LeiosOfferBook()),
        "a rung with no offer must cost zero sockets, not twelve blind guesses");
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) an empty wave must not crash the rung — ArrayBlockingQueue(0) throws")
  void offerOnlyEmptyWaveIsSurvivable() {
    // race() sizes its verdict queue from the wave; a zero-capacity ArrayBlockingQueue throws.
    assertDoesNotThrow(() -> waveOfOfferOnly(ring(12), 4, 0, new LeiosOfferBook()));
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) offer-only dials the closure offerer and nobody else")
  void offerOnlyDialsTheClosureOfferer() {
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(POINT, src(9));

    assertEquals(List.of("s9.example"), waveOfOfferOnly(ring(12), 4, 0, book));
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) offer-only still accepts a body offer — it is an offer, not a guess")
  void offerOnlyAcceptsABodyOfferer() {
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordBody(POINT, src(8));

    assertEquals(List.of("s8.example"), waveOfOfferOnly(ring(12), 4, 0, book));
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) offer-only is OFF by default — unset reproduces today's blind wave")
  void offerOnlyIsOffByDefault() {
    assertEquals(
        4,
        waveOf(ring(12), 4, 0, new LeiosOfferBook()).size(),
        "unset must still dial the full blind width");
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) offerers do not widen the wave — the one-dial-per-source ceiling is unchanged")
  void offerersDoNotWidenTheWave() {
    LeiosOfferBook book = new LeiosOfferBook();
    for (int i = 4; i < 12; i++) {
      book.recordClosure(POINT, src(i));
    }

    List<String> dialed = waveOf(ring(12), 4, 0, book);

    assertEquals(4, dialed.size(), "a book full of offerers still costs exactly `width` sockets");
  }

  // -------------------------------------------------------------------------------------------
  // OFFER-ONLY SWEEP + ROTATION: closure-prefetch (path=SWEEP), the CertRB backstop and the
  // salvage rungs must never blind-request an EB no peer offered. Observed live on darwin-2 /
  // Leios W49 with offerOnly=true AND offerExclusive=true: prefetch still opened FRESH
  // connections to closure.peers and requested un-offered EBs (policy=BLIND / NO_EB_REPLY),
  // and upstream Haskell relays dropped our connections with ExnLeiosUnknownBlockRequested
  // (1,211 drops from our IP). The racing in-window rungs already gated on the book; the sweep
  // and the rotation below did not — this section pins that they do now.
  // -------------------------------------------------------------------------------------------

  /** Run {@code body} with the offer-only property armed, restoring the prior value after. */
  private static <T> T withOfferOnly(java.util.function.Supplier<T> body) {
    String prop = "cardano.bean.leios.closure.offerOnly";
    String prior = System.getProperty(prop);
    System.setProperty(prop, "true");
    try {
      return body.get();
    } finally {
      if (prior == null) {
        System.clearProperty(prop);
      } else {
        System.setProperty(prop, prior);
      }
    }
  }

  /** One book-aware sweep over a ring(4), recording every dial and observer event. */
  private record SweepSeen(List<String> dialed, List<String> observed, boolean held) {}

  private static SweepSeen sweepOf(
      LeiosClosureSources sources, LeiosOfferBook book, LeiosClosureSource... winners) {
    List<String> dialed = new CopyOnWriteArrayList<>();
    List<String> observed = new CopyOnWriteArrayList<>();
    Set<LeiosClosureSource> held = Set.of(winners);
    boolean ok =
        sources.sweep(
            POINT,
            WAVE_BUDGET_NANOS,
            (source, point, timeout) -> {
              dialed.add(source.host());
              return held.contains(source)
                  ? ClosureFetchOutcome.SERVED
                  : ClosureFetchOutcome.NO_EB_REPLY;
            },
            (source, point, outcome, elapsedMillis) -> observed.add(source.host()),
            book);
    return new SweepSeen(dialed, observed, ok);
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) THE FIX: offer-only sweep dials NOTHING with no offer — 0 blind requests")
  void offerOnlySweepDialsNothingWithoutAnOffer() {
    SweepSeen emptyBook = withOfferOnly(() -> sweepOf(ring(4), new LeiosOfferBook()));
    assertFalse(emptyBook.held());
    assertTrue(emptyBook.dialed().isEmpty(), "no offer must cost zero sockets: " + emptyBook);
    assertTrue(emptyBook.observed().isEmpty(), "no dial means no observer event: " + emptyBook);

    SweepSeen nullBook = withOfferOnly(() -> sweepOf(ring(4), null));
    assertFalse(nullBook.held());
    assertTrue(nullBook.dialed().isEmpty(), "no book is the same statement: nobody offered");
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) THE FIX: offer-only sweep fetches ONLY from offering peers, closure first")
  void offerOnlySweepDialsOnlyOfferingPeers() {
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(POINT, src(2));
    book.recordBody(POINT, src(1));

    SweepSeen seen = withOfferOnly(() -> sweepOf(ring(4), book, src(1)));

    assertTrue(seen.held(), "an offering peer serves the EB");
    assertEquals(
        List.of("s2.example", "s1.example"),
        seen.dialed(),
        "closure-offerer first, then the body-offerer — and nobody else");
    assertEquals(seen.dialed(), seen.observed(), "every dial is journalled, no phantom events");
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) offer-only sweep ignores a stale offer from outside the configured ring")
  void offerOnlySweepSkipsNonRingOfferers() {
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(POINT, new LeiosClosureSource("outsider.example", 3001, 164));

    SweepSeen seen = withOfferOnly(() -> sweepOf(ring(4), book));

    assertFalse(seen.held());
    assertTrue(
        seen.dialed().isEmpty(),
        "a stale book entry must never aim a dial outside the ring: " + seen);
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) offer-only OFF: the sweep stays blind even with a full book — rollback pinned")
  void offerOnlyOffSweepIgnoresTheBook() {
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(POINT, src(2));
    book.recordBody(POINT, src(1));

    SweepSeen seen = sweepOf(ring(4), book); // property unset: today's blind sweep

    assertFalse(seen.held(), "nobody serves in this script");
    assertEquals(
        List.of("s0.example", "s1.example", "s2.example", "s3.example"),
        seen.dialed(),
        "unset property must still sweep the whole ring in order");
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) THE FIX: offer-only salvage rungs dial NOTHING with no offer")
  void offerOnlyRotatingDialsNothingWithoutAnOffer() {
    List<String> dialed = new CopyOnWriteArrayList<>();
    LeiosClosurePuller.Dialer dialer =
        withOfferOnly(
            () ->
                ring(4)
                    .rotatingDialer(
                        (source, point, timeout) -> {
                          dialed.add(source.host());
                          return ClosureFetchOutcome.NO_EB_REPLY;
                        },
                        LeiosClosureSources.AttemptObserver.NONE,
                        new LeiosOfferBook()));

    for (int rung = 0; rung < 4; rung++) {
      assertFalse(dialer.pull(POINT, WAVE_BUDGET_NANOS, rung), "rung " + rung + " must miss clean");
    }
    assertTrue(dialed.isEmpty(), "four rungs with no offer must cost zero sockets");
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) THE FIX: offer-only salvage rungs rotate ONLY among offering peers")
  void offerOnlyRotatingDialsOnlyOfferers() {
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(POINT, src(1));
    book.recordClosure(POINT, src(2));
    List<String> dialed = new CopyOnWriteArrayList<>();
    LeiosClosurePuller.Dialer dialer =
        withOfferOnly(
            () ->
                ring(4)
                    .rotatingDialer(
                        (source, point, timeout) -> {
                          dialed.add(source.host());
                          return ClosureFetchOutcome.NO_EB_REPLY;
                        },
                        LeiosClosureSources.AttemptObserver.NONE,
                        book));

    for (int rung = 0; rung < 4; rung++) {
      dialer.pull(POINT, WAVE_BUDGET_NANOS, rung);
    }

    assertEquals(
        List.of("s1.example", "s2.example", "s1.example", "s2.example"),
        dialed,
        "rungs rotate through the offerers in offer order — s0/s3 never dialled");
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) offer-only OFF: salvage rungs rotate blind even with a full book")
  void offerOnlyOffRotatingIgnoresTheBook() {
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(POINT, src(1));
    List<String> dialed = new CopyOnWriteArrayList<>();
    // Property unset: the no-book rotation — today's blind one-per-rung dial.
    LeiosClosurePuller.Dialer dialer =
        ring(4)
            .rotatingDialer(
                (source, point, timeout) -> {
                  dialed.add(source.host());
                  return ClosureFetchOutcome.NO_EB_REPLY;
                },
                LeiosClosureSources.AttemptObserver.NONE,
                book);

    for (int rung = 0; rung < 4; rung++) {
      dialer.pull(POINT, WAVE_BUDGET_NANOS, rung);
    }

    assertEquals(
        List.of("s0.example", "s1.example", "s2.example", "s3.example"),
        dialed,
        "unset property must keep today's blind rotation");
  }
}
