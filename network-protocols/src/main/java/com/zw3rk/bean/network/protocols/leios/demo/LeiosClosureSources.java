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

import com.zw3rk.bean.network.mux.NodeFatal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * The ordered set of peers an EB tx closure may be fetched from — <b>primary first</b>.
 *
 * <p><b>Why this exists.</b> Until 2026-08-26 every closure fetch — all six {@link
 * LeiosClosurePuller} ladder rungs <em>and</em> the targeted CertRB backstop — dialed the single
 * {@code --target} upstream. One transient miss was therefore unrecoverable: on 2026-08-25 the
 * closure for EB {@code 9db9c96f625f} (announce slot 1581003) could not be obtained inside the ~40
 * s ladder budget, the certifying RB at slot 1581015 applied BODY-ONLY, and the local UTxO/σ
 * diverged from the chain. The cost was 59 consecutive orphaned forges and a terminal vote/certify
 * suspension that only a from-genesis rebuild cleared. The data was never actually gone — the same
 * host served that closure fine during the rebuild — so a second source would have prevented all of
 * it.
 *
 * <h2>Two policies, because the two callers have different budgets</h2>
 *
 * <ul>
 *   <li>{@link #rotatingDialer} — <b>one source per rung</b>. The ladder's early rungs live inside
 *       the vote window with a 1.5 s per-reply bound; sweeping N sources serially inside one rung
 *       would spend N × 1.5 s and eat the next rung's slot, silently breaking the front-loaded
 *       schedule {@link LeiosClosurePuller} documents. Rotating keeps every rung's cost identical
 *       to the single-source case while still reaching every source across the six rungs.
 *   <li>{@link #sweep} — <b>every source, in order, until one answers</b>. Used by the targeted
 *       CertRB backstop, which runs after the vote window is already lost. There is no schedule
 *       left to protect there, so breadth beats timing.
 *   <li>{@link #racingDialer} — <b>many sources at once, first success wins</b> (2026-09-03). The
 *       rotating rule above rules out <em>serial</em> breadth inside a rung, and only that: a
 *       concurrent fan-out costs ~1 RTT, not N × 1.5 s. Measured on magic-164, one-per-rung meant
 *       just 3 of the operator's 12 sources were asked before the vote window shut, and 12.3% of
 *       votable RBs were lost to {@code NO_CLOSURE_LADDER_EXHAUSTED}. This is the in-window
 *       policy; the salvage rungs keep {@link #rotatingDialer}, which is cheaper and has time.
 * </ul>
 *
 * <p>Duplicates collapse by value: passing the same host as both {@code --target} and {@code
 * --peers} (exactly how the magic-164 producer is configured) must not dial it twice.
 */
public final class LeiosClosureSources {

  /**
   * Dial ONLY the peers that offered this EB's closure, when any did.
   *
   * <p>A {@code BlockTxsOffer} is upstream's statement that the offering peer's own closure
   * COMPLETED, so it is the one signal in the wave that is not a guess. Once we hold it, the rest
   * of the width is contention: measured on magic-164 (2026-09-04) the ring answered {@code
   * EB_ABSENT} 7083 times against {@code SERVED} 845 — 8.4 wasted dials for every useful one,
   * racing the dial that will answer for the same sockets and the same virtual threads.
   *
   * <p>A bare body offer does NOT qualify: {@code BlockOffer} follows body insertion while the
   * closure may still be assembling, so it keeps the blind halves as insurance.
   *
   * <p>OFF by default: this narrows live fetch traffic, so it stays opt-in until measured, exactly
   * as {@code targetLast} did.
   */
  public static final String OFFER_EXCLUSIVE_PROPERTY = "cardano.bean.leios.closure.offerExclusive";

  /**
   * Never dial a peer that has not offered this EB. The strict form of {@link
   * #OFFER_EXCLUSIVE_PROPERTY}: where that one only collapses the wave once an offer exists, this
   * one also refuses to blind-dial when none does — the rung costs zero sockets and the ladder
   * tries again, by which time the offer has usually landed.
   *
   * <p><b>Why waiting beats guessing.</b> Measured on magic-164 (2026-09-05), 15 of 17 tracked
   * points DID acquire a closure offer ({@code offer-book closure-pts=15 pts=17}) — but rung 0
   * fires off the header announce, before the offer arrives, so we blind-dialled anyway: 1334
   * dials across 147 EBs for {@code EB_ABSENT} 1023 against {@code SERVED} 135. The offers were
   * coming; we just asked the network first. This waits for the SIGNAL rather than for a fixed
   * {@code announceDeferMillis} interval, which is the form of the defer that was tried and
   * falsified.
   *
   * <p>A body offer still counts: it is a peer telling us something true about this EB, not a
   * guess. Only the blind halves are removed.
   *
   * <p>OFF by default, and strictly narrower than {@code offerExclusive} — with no offer at all
   * this dials NOTHING, so it can starve acquisition if the offer intake is unhealthy. That is the
   * risk it trades for: it is only correct while {@code offer-book closure-pts} tracks {@code
   * pts}.
   */
  public static final String OFFER_ONLY_PROPERTY = "cardano.bean.leios.closure.offerOnly";

  /**
   * Share of a rung's wave spent re-dialling sources that already answered absent for this EB:
   * {@code REDIAL_NUMERATOR/REDIAL_DENOMINATOR}, i.e. half. See {@link #claimWave}.
   */
  private static final int REDIAL_NUMERATOR = 1;

  private static final int REDIAL_DENOMINATOR = 2;

  private final List<LeiosClosureSource> sources;

  /**
   * Fetches {@code point}'s closure from ONE named source. Must never throw — an upstream
   * error-kill is an expected outcome — but a violation is contained here anyway, because a
   * throwing source must not cost the remaining sources their turn.
   */
  @FunctionalInterface
  public interface SourceFetcher {
    boolean fetch(LeiosClosureSource source, DemoPoint point, long replyTimeoutNanos);
  }

  private LeiosClosureSources(List<LeiosClosureSource> sources) {
    this.sources = List.copyOf(sources);
  }

  /**
   * The primary ({@code --target}) followed by {@code extras} in the order given, de-duplicated. A
   * null entry in {@code extras} is skipped so a partially-configured peer list cannot NPE the fold
   * path; a null {@code primary} is a wiring bug and fails loudly.
   */
  public static LeiosClosureSources of(
      LeiosClosureSource primary, Collection<LeiosClosureSource> extras) {
    Objects.requireNonNull(primary, "primary closure source");
    LinkedHashSet<LeiosClosureSource> ordered = new LinkedHashSet<>();
    ordered.add(primary);
    if (extras != null) {
      for (LeiosClosureSource extra : extras) {
        if (extra != null) {
          ordered.add(extra);
        }
      }
    }
    return new LeiosClosureSources(new ArrayList<>(ordered));
  }

  /** Just the primary — the pre-2026-08-26 behaviour, kept for callers with nothing else to try. */
  public static LeiosClosureSources single(LeiosClosureSource primary) {
    return of(primary, List.of());
  }

  /**
   * Every source in the order given, de-duplicated — the peerless form with no {@code --target}
   * primary (possibly empty: a sole-producer devnet names no closure source and fetches none).
   * Null entries are skipped, as in {@link #of(LeiosClosureSource, Collection)}.
   *
   * <p>An empty ring is valid and dials nothing: {@link #sweep}, {@link #rotatingDialer} and
   * {@link #racingDialer} all report a miss ({@code false} / {@link
   * ClosureFetchOutcome#FETCH_FAILED}) without calling the fetcher, instead of dividing by the
   * ring size.
   */
  public static LeiosClosureSources of(Collection<LeiosClosureSource> sources) {
    LinkedHashSet<LeiosClosureSource> ordered = new LinkedHashSet<>();
    if (sources != null) {
      for (LeiosClosureSource source : sources) {
        if (source != null) {
          ordered.add(source);
        }
      }
    }
    return new LeiosClosureSources(new ArrayList<>(ordered));
  }

  /** The sources in dial order, primary first. */
  public List<LeiosClosureSource> all() {
    return sources;
  }

  /** How many distinct sources will be dialed. */
  public int size() {
    return sources.size();
  }

  /**
   * As {@link SourceFetcher} but reporting the per-source {@link ClosureFetchOutcome} instead of a
   * bare held/missed. Same never-throw contract; a throw (or a null outcome) is contained as {@link
   * ClosureFetchOutcome#FETCH_FAILED}.
   */
  @FunctionalInterface
  public interface OutcomeSourceFetcher {
    ClosureFetchOutcome fetch(LeiosClosureSource source, DemoPoint point, long replyTimeoutNanos);
  }

  /**
   * Told about every source an outcome sweep dialled: which source, for which point, how it went,
   * and the wall-clock ms the dial took. Diagnostics only — a throwing observer is contained and
   * never costs the sweep its remaining sources. This is the seam the 2026-08-30 incident review
   * asked for: per-attempt forensics instead of a bare attempt count at concession time.
   */
  @FunctionalInterface
  public interface AttemptObserver {
    void attempted(
        LeiosClosureSource source,
        DemoPoint point,
        ClosureFetchOutcome outcome,
        long elapsedMillis);

    AttemptObserver NONE = (source, point, outcome, elapsedMillis) -> {};
  }

  /**
   * Try every source in order, stopping at the first that reports the closure held. Returns {@code
   * false} only when all of them missed. Never throws.
   */
  public boolean sweep(DemoPoint point, long replyTimeoutNanos, SourceFetcher fetcher) {
    return sweep(
        point,
        replyTimeoutNanos,
        (source, p, timeout) ->
            fetcher.fetch(source, p, timeout)
                ? ClosureFetchOutcome.SERVED
                : ClosureFetchOutcome.FETCH_FAILED,
        AttemptObserver.NONE);
  }

  /**
   * As {@link #sweep(DemoPoint, long, SourceFetcher)} — same order, same stop-at-first-held, same
   * containment — but the fetcher reports a per-source {@link ClosureFetchOutcome} and every dial
   * is reported to {@code observer} with its elapsed wall-clock ms.
   */
  public boolean sweep(
      DemoPoint point,
      long replyTimeoutNanos,
      OutcomeSourceFetcher fetcher,
      AttemptObserver observer) {
    return sweep(point, replyTimeoutNanos, fetcher, observer, null);
  }

  /**
   * Book-aware sweep: the CertRB backstop and the closure-prefetch dial consult the offer book
   * FIRST when {@link #OFFER_ONLY_PROPERTY} is armed. Under offer-only only peers that offered
   * this EB (closure-offerers, then body-offerers) are dialled; with no offer the sweep returns a
   * miss having spent zero sockets, so an un-offered EB never costs a blind {@code
   * ExnLeiosUnknownBlockRequested} drop on an upstream Haskell relay. With offer-only off (the
   * default) the book is ignored and the sweep is byte-for-byte today's blind wave.
   *
   * <p>A {@code null} book under offer-only is the same statement as an empty one — nobody
   * offered — so it also dials nothing, exactly as {@link #racingDialer} already does. Callers
   * that run before any offer intake exists (the boot-replay fetcher) keep the no-book overload,
   * which is their explicit non-offer-only path.
   */
  public boolean sweep(
      DemoPoint point,
      long replyTimeoutNanos,
      OutcomeSourceFetcher fetcher,
      AttemptObserver observer,
      LeiosOfferBook offerBook) {
    if (Boolean.getBoolean(OFFER_ONLY_PROPERTY)) {
      List<LeiosClosureSource> allowed = offerOnlySources(point, offerBook);
      if (allowed.isEmpty()) {
        return false; // nobody offered: no dial, no observer event, a clean miss
      }
      return sweepOver(allowed, point, replyTimeoutNanos, fetcher, observer);
    }
    return sweepOver(sources, point, replyTimeoutNanos, fetcher, observer);
  }

  /**
   * The sweep for an EB a <b>chain block certifies</b>: the certifying-fetch budget, the closure
   * repair, the forward judge's held block (CN55) and the boot replay. Under {@link
   * #OFFER_ONLY_PROPERTY} the offering peers are dialled first, as in {@link #sweep(DemoPoint,
   * long, OutcomeSourceFetcher, AttemptObserver, LeiosOfferBook)}, and then the rest of the ring
   * in ring order. With offer-only off this is exactly that sweep.
   *
   * <p><b>Why a certified point is not gated.</b> Offer-only waits for a signal, the offer, that
   * says a peer holds the EB. That wait is right at announce time, when the offer is still on its
   * way. A certificate is a stronger form of the same signal: a voting quorum held the closure. It
   * is also the only signal left for an EB announced while this node was down or not following,
   * whose offers went to a connection that did not exist and will never be sent again. Gating
   * that point on the book dialled nothing, forever: on 2026-12-12 the darwin-2 Leios producer
   * came back from a 15-minute outage and stayed HELD (CN55) at the block certifying EB
   * 5c7b133246fc. Every prefetch was a {@code MISS elapsedMs=0}, and the chain never advanced.
   * Upstream serves {@code MsgLeiosBlockRequest} by point for every EB it holds, so the ring is
   * the right place to ask. Fail-closed is unchanged: a miss here still holds the certifying
   * block; nothing is adopted without its closure.
   */
  public boolean sweepCertified(
      DemoPoint point,
      long replyTimeoutNanos,
      OutcomeSourceFetcher fetcher,
      AttemptObserver observer,
      LeiosOfferBook offerBook) {
    if (!Boolean.getBoolean(OFFER_ONLY_PROPERTY)) {
      return sweepOver(sources, point, replyTimeoutNanos, fetcher, observer);
    }
    LinkedHashSet<LeiosClosureSource> order =
        new LinkedHashSet<>(offerOnlySources(point, offerBook));
    order.addAll(sources);
    return sweepOver(new ArrayList<>(order), point, replyTimeoutNanos, fetcher, observer);
  }

  /**
   * The peers this EB may be asked of under {@link #OFFER_ONLY_PROPERTY}: closure-offerers first
   * (announced completeness), then body-offerers, each in offer order — the same ranking {@link
   * #claimWave} leads its wave with. Restricted to ring members, so a stale book entry can never
   * aim a dial outside the configured sources. Empty when nobody offered (or there is no book).
   */
  private List<LeiosClosureSource> offerOnlySources(DemoPoint point, LeiosOfferBook offerBook) {
    if (offerBook == null) {
      return List.of();
    }
    LinkedHashSet<LeiosClosureSource> allowed = new LinkedHashSet<>();
    for (LeiosClosureSource source : offerBook.closureOfferers(point)) {
      if (sources.contains(source)) {
        allowed.add(source);
      }
    }
    for (LeiosClosureSource source : offerBook.bodyOfferers(point)) {
      if (sources.contains(source)) {
        allowed.add(source);
      }
    }
    return new ArrayList<>(allowed);
  }

  /** The sweep loop itself, over an already-chosen source order. Never throws. */
  private boolean sweepOver(
      List<LeiosClosureSource> order,
      DemoPoint point,
      long replyTimeoutNanos,
      OutcomeSourceFetcher fetcher,
      AttemptObserver observer) {
    for (LeiosClosureSource source : order) {
      long startNanos = System.nanoTime();
      ClosurePullTimers.Pull pull =
          ClosurePullTimers.begin(
              ClosurePullTimers.PATH_SWEEP, ClosurePullTimers.NO_RUNG, source, point);
      ClosureFetchOutcome outcome;
      try {
        outcome =
            ClosurePullTimers.within(pull, () -> fetcher.fetch(source, point, replyTimeoutNanos));
        if (outcome == null) {
          outcome = ClosureFetchOutcome.FETCH_FAILED; // contract violation, contained
        }
      } catch (RuntimeException contractViolation) {
        // The fetcher contract is never-throw. Containing it here is the whole point: the fault
        // this class exists to fix was one bad source ending the acquisition entirely.
        outcome = ClosureFetchOutcome.FETCH_FAILED;
      }
      ClosurePullTimers.finish(pull, outcome);
      long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;
      try {
        observer.attempted(source, point, outcome, elapsedMillis);
      } catch (RuntimeException observerBug) {
        // Observability must never cost the fetch its remaining sources.
      }
      if (outcome.held()) {
        return true;
      }
    }
    return false;
  }

  /**
   * A {@link LeiosClosurePuller.Dialer} that dials source {@code attempt % size()} — one source per
   * ladder rung, so each rung costs exactly one dial (see the class doc). The 2-arg legacy form
   * routes to the primary, preserving the original contract for callers that have no rung index.
   */
  public LeiosClosurePuller.Dialer rotatingDialer(SourceFetcher fetcher) {
    return rotatingDialer(
        (source, point, replyTimeoutNanos) ->
            fetcher.fetch(source, point, replyTimeoutNanos)
                ? ClosureFetchOutcome.SERVED
                : ClosureFetchOutcome.FETCH_FAILED,
        AttemptObserver.NONE);
  }

  /**
   * As {@link #rotatingDialer(SourceFetcher)} but reporting the per-rung {@link
   * ClosureFetchOutcome} to {@code observer} — the seam the 2026-08-30 incident review asked for:
   * per-attempt forensics for the ladder itself, not just the backstop {@link #sweep}. Same
   * never-throw containment for both the fetcher and the observer.
   */
  public LeiosClosurePuller.Dialer rotatingDialer(
      OutcomeSourceFetcher fetcher, AttemptObserver observer) {
    return rotatingDialer(fetcher, observer, null);
  }

  /**
   * Book-aware rotation: the ladder's salvage rungs consult the offer book FIRST when {@link
   * #OFFER_ONLY_PROPERTY} is armed. Under offer-only a rung dials only a peer that offered this
   * EB (rotating among the offerers by rung, so repeated rungs still spread); with no offer the
   * rung returns a miss having spent zero sockets, and the ladder tries again when an offer may
   * have landed. With offer-only off (the default) the book is ignored and the rotation is
   * today's blind one-per-rung dial.
   *
   * <p>A {@code null} book under offer-only is the same statement as an empty one — nobody
   * offered — so it also dials nothing, exactly as {@link #racingDialer} already does.
   */
  public LeiosClosurePuller.Dialer rotatingDialer(
      OutcomeSourceFetcher fetcher, AttemptObserver observer, LeiosOfferBook offerBook) {
    boolean offerOnly = Boolean.getBoolean(OFFER_ONLY_PROPERTY);
    return new LeiosClosurePuller.Dialer() {
      @Override
      public boolean pull(DemoPoint point, long replyTimeoutNanos) {
        return pull(point, replyTimeoutNanos, 0);
      }

      @Override
      public boolean pull(DemoPoint point, long replyTimeoutNanos, int attempt) {
        if (sources.isEmpty()) {
          return false; // peerless ring: nothing to dial, a miss (floorMod by zero would throw)
        }
        LeiosClosureSource source;
        if (offerOnly) {
          List<LeiosClosureSource> allowed =
              LeiosClosureSources.this.offerOnlySources(point, offerBook);
          if (allowed.isEmpty()) {
            return false; // nobody offered: no dial, and the ladder retries on a later rung
          }
          source = allowed.get(Math.floorMod(attempt, allowed.size()));
        } else {
          source = sources.get(Math.floorMod(attempt, sources.size()));
        }
        return LeiosClosureSources.this.attempt(
            source, point, attempt, replyTimeoutNanos, fetcher, observer);
      }
    };
  }

  /**
   * As {@link OutcomeSourceFetcher}, additionally publishing the <b>live connection</b> to {@code
   * connection} the moment it exists, so a race that has already been won can close it at once
   * instead of leaving it to time out.
   *
   * <p>This seam is not cosmetic. A closure dial's blocking wait is {@code
   * MuxChannel.receiveItem(timeout)}, which is <em>uninterruptible by contract</em> ({@code
   * MuxChannel.java:350-356}: an interrupt is remembered and restored, and only the deadline
   * exits the wait). Interrupting a loser therefore does NOT unblock it — closing its mux does
   * ({@code Mux.close()} → {@code MuxChannel.closeChannel()} signals the waiter, which then throws
   * {@code MuxException}). The racer does both.
   *
   * <p>Same never-throw contract as {@link OutcomeSourceFetcher}; the {@code connection} consumer
   * is safe to call more than once and safe to ignore.
   */
  @FunctionalInterface
  public interface RacingSourceFetcher {
    ClosureFetchOutcome fetch(
        LeiosClosureSource source,
        DemoPoint point,
        long replyTimeoutNanos,
        Consumer<AutoCloseable> connection);

    /** A fetcher with nothing to cancel — the race falls back to interrupt + the reply bound. */
    static RacingSourceFetcher of(OutcomeSourceFetcher plain) {
      return (source, point, replyTimeoutNanos, connection) ->
          plain.fetch(source, point, replyTimeoutNanos);
    }
  }

  /**
   * A {@link LeiosClosurePuller.Dialer} that dials up to {@code maxInFlight} sources
   * <b>concurrently</b> per rung and returns at the <b>first success</b>, cancelling the losers.
   *
   * <p><b>Why (magic-164, 2026-09-01/02).</b> 12.3% of votable RBs were lost to {@code
   * NO_CLOSURE_LADDER_EXHAUSTED} — every rung missed, so bean never even cast — and {@code
   * seen2closure} sat at a p50 of ~2650 ms against the 4000 ms vote window {@code [announce+3,
   * announce+7]}. Only the rungs inside {@link LeiosClosurePuller#IN_WINDOW_HORIZON_MILLIS} fire
   * before that window shuts, so with {@link #rotatingDialer} exactly THREE of the operator's
   * twelve configured sources were ever asked in time. The one-per-rung rule was argued against a
   * <em>serial</em> sweep ("N × 1.5 s eats the next rung's slot"); a concurrent fan-out costs ~1
   * RTT, not N × 1.5 s, so that argument never reached racing.
   *
   * <h4>Shape</h4>
   *
   * <ul>
   *   <li><b>Wave.</b> Rung {@code r} dials the {@code maxInFlight}-wide window starting at ring
   *       index {@code r × maxInFlight}, so successive rungs cover fresh sources: 4 wide over the
   *       three in-window rungs reaches all twelve, each exactly once, instead of three.
   *   <li><b>First success wins.</b> The rung returns as soon as one source reports {@link
   *       ClosureFetchOutcome#held()} — never after the slowest source's deadline.
   *   <li><b>Losers are cancelled</b> — connection closed (see {@link RacingSourceFetcher}) and
   *       thread interrupted — so a win costs one closure, not {@code maxInFlight} lingering
   *       sockets.
   *   <li><b>Rung budget.</b> The rung stops WAITING at {@code replyTimeoutNanos} even if dials are
   *       still out, so one hung source can no longer eat the next rung's slot — which the serial
   *       ladder could (its 1.5 s bound covers the reply, not the 10 s TCP connect).
   *   <li><b>One dial per source at a time.</b> A source with a dial still in flight is skipped and
   *       the wave takes the next free one, so this dialer's steady-state connection count is
   *       bounded by {@link #size()} no matter how many EB ladders overlap — the hard bound that
   *       {@code LeiosClosurePuller.MAX_CONCURRENT_PULLS} alone can no longer give once a rung
   *       returns while its losers are still winding down. A fully saturated ring still makes the
   *       rung's one nominal dial (see {@link #claimWave}), so racing never dials LESS than the
   *       ladder it replaces.
   * </ul>
   *
   * <p>Every dialled source still reaches {@code observer} with its outcome and elapsed ms — a
   * loser's report simply arrives after the rung returned, and carries {@link
   * ClosureFetchOutcome#RACE_ABANDONED} when the race, not the peer, ended it.
   */
  public LeiosClosurePuller.Dialer racingDialer(
      RacingSourceFetcher fetcher, AttemptObserver observer, int maxInFlight) {
    return racingDialer(fetcher, observer, maxInFlight, null);
  }

  /**
   * As above, consulting {@code offerBook} FIRST when composing each rung's wave (see {@link
   * #claimWave}): peers that offered this point's closure lead, then peers that offered its body,
   * then today's absent-redial / fresh-rotation halves fill the remainder.
   *
   * <p>{@code null} — or an empty book — reproduces the pre-offer-graph wave exactly, which is the
   * rollback: the leading terms contribute nothing and the two halves see the same width and the
   * same ring position they saw before.
   */
  public LeiosClosurePuller.Dialer racingDialer(
      RacingSourceFetcher fetcher,
      AttemptObserver observer,
      int maxInFlight,
      LeiosOfferBook offerBook) {
    return racingDialer(fetcher, observer, maxInFlight, offerBook, LeiosClosureHedge.OFF);
  }

  /**
   * As above, <b>hedged</b> ({@link LeiosClosureHedge}): while a rung's race has no winner, every
   * {@code hedge.hedgeMillis()} one more eligible source joins it (see {@link #claimHedge}), and a
   * closure offer for the point that arrives mid-race joins at once. The slow dials keep running;
   * the first full closure wins and every other dial is cancelled as before. {@code null} or
   * {@link LeiosClosureHedge#OFF} is the overload above exactly.
   */
  public LeiosClosurePuller.Dialer racingDialer(
      RacingSourceFetcher fetcher,
      AttemptObserver observer,
      int maxInFlight,
      LeiosOfferBook offerBook,
      LeiosClosureHedge hedge) {
    Objects.requireNonNull(fetcher, "racing fetcher");
    LeiosClosureHedge hedging = hedge == null ? LeiosClosureHedge.OFF : hedge;
    // One dial per source at a time, across every rung and every concurrently-racing EB ladder.
    ConcurrentHashMap<LeiosClosureSource, Attempt> inFlight = new ConcurrentHashMap<>();
    int width = Math.max(1, Math.min(maxInFlight, sources.size()));
    AbsentMemory absent = new AbsentMemory();
    // Read once per dialer, not per rung: the wave path runs inside the vote window.
    boolean offerExclusive = Boolean.getBoolean(OFFER_EXCLUSIVE_PROPERTY);
    boolean offerOnly = Boolean.getBoolean(OFFER_ONLY_PROPERTY);
    return new LeiosClosurePuller.Dialer() {
      @Override
      public boolean pull(DemoPoint point, long replyTimeoutNanos) {
        return pull(point, replyTimeoutNanos, 0);
      }

      @Override
      public boolean pull(DemoPoint point, long replyTimeoutNanos, int attempt) {
        return race(
            point, replyTimeoutNanos, attempt, fetcher, observer, width, inFlight, absent,
            offerBook, offerExclusive, offerOnly, hedging);
      }
    };
  }

  /**
   * Which sources have already answered {@link ClosureFetchOutcome#EB_ABSENT} for a given EB.
   *
   * <p>An absent answer means "I do not hold this EB <b>yet</b>" — it is cheap (measured p50 92 ms,
   * p90 550 ms) and true only for the instant it was given. Availability is monotone in time, so
   * the peers most likely to change their answer are precisely the ones that just said no. Before
   * this memory existed the ring rotation moved each rung onto FRESH sources instead, and the
   * result was measurable: over one run, 148 distinct (EB, peer) absent answers produced
   * <b>zero</b> re-dials that later served, and only 34 of 3277 (EB, peer) pairs were dialled more
   * than once at all. We never went back to ask again.
   *
   * <p>Bounded by {@link #MAX_TRACKED_POINTS} in insertion order: an EB whose ladder has finished
   * is never consulted again, so evicting the oldest is free.
   */
  private static final class AbsentMemory {
    private static final int MAX_TRACKED_POINTS = 64;

    private final Map<DemoPoint, Set<LeiosClosureSource>> byPoint =
        new LinkedHashMap<>(MAX_TRACKED_POINTS, 0.75f, false) {
          @Override
          protected boolean removeEldestEntry(Map.Entry<DemoPoint, Set<LeiosClosureSource>> e) {
            return size() > MAX_TRACKED_POINTS;
          }
        };

    synchronized void record(DemoPoint point, LeiosClosureSource source) {
      byPoint.computeIfAbsent(point, k -> new LinkedHashSet<>()).add(source);
    }

    synchronized Set<LeiosClosureSource> forPoint(DemoPoint point) {
      Set<LeiosClosureSource> known = byPoint.get(point);
      return known == null ? Set.of() : new LinkedHashSet<>(known);
    }

    synchronized void forget(DemoPoint point) {
      byPoint.remove(point);
    }
  }

  /** One in-flight racing dial: its cancellation state, connection handle, and thread. */
  private static final class Attempt {
    private static final int RUNNING = 0;
    private static final int CANCELLED = 1;
    private static final int SETTLED = 2;

    final LeiosClosureSource source;

    /**
     * True when this attempt holds the source's one-dial-at-a-time claim, so only it releases the
     * claim on the way out. False for the saturation fallback below, which deliberately dials
     * alongside an existing claim and must not release the claim it never took.
     */
    final boolean claimed;

    /** The claim map this attempt's claim lives in; {@code null} when it holds none. */
    private final ConcurrentHashMap<LeiosClosureSource, Attempt> claims;

    private final AtomicBoolean claimReleased = new AtomicBoolean();
    private final AtomicInteger state = new AtomicInteger(RUNNING);

    /** The closure-pull timer path: {@code RACE} for the wave, {@code HEDGE}/{@code JOIN} after. */
    volatile String path = ClosurePullTimers.PATH_RACE;

    /** Whether this attempt reported the closure held; written before its verdict is queued. */
    volatile boolean held;
    private volatile AutoCloseable connection;
    private volatile Thread thread;

    Attempt(LeiosClosureSource source, ConcurrentHashMap<LeiosClosureSource, Attempt> claims) {
      this.source = source;
      this.claimed = claims != null;
      this.claims = claims;
    }

    /**
     * Give the source's claim back, once. {@code remove(key, this)} so a newer attempt's claim on
     * the same source is never released by an older one.
     */
    void releaseClaim() {
      if (claims != null && claimReleased.compareAndSet(false, true)) {
        claims.remove(source, this);
      }
    }

    /** The fetcher published its live connection; close it right away if we already lost. */
    void register(AutoCloseable live) {
      connection = live;
      if (state.get() == CANCELLED) {
        closeQuietly(live);
      }
    }

    /** Another source won (or the ladder is stopping): tear this dial down now. */
    void cancel() {
      if (!state.compareAndSet(RUNNING, CANCELLED)) {
        return; // already settled or already cancelled
      }
      AutoCloseable live = connection;
      closeQuietly(live); // the ONLY thing that unblocks an uninterruptible mux receive
      if (live instanceof LeiosFetchLinks.SharedHandle) {
        // A pull over a shared intake link: closing the handle only asks it to stop before its
        // next request. No interrupt — on JDK 25 an interrupt reaching a virtual thread blocked
        // in a socket write closes the socket, and that socket is the intake's, not ours.
        // The pull may still wait for an in-flight reply; the link reads that off itself, so the
        // source's claim goes back now and a later rung may use the source again (a busy link
        // then dials fresh).
        releaseClaim();
        return;
      }
      Thread t = thread;
      if (t != null) {
        t.interrupt(); // ...and the thing that unblocks everything else
      }
    }

    /** True iff {@link #cancel()} won the race against this dial concluding on its own. */
    boolean settleAndWasCancelled() {
      return !state.compareAndSet(RUNNING, SETTLED);
    }

    private static void closeQuietly(AutoCloseable c) {
      if (c == null) {
        return;
      }
      try {
        c.close();
      } catch (Exception teardownFailed) {
        // Best effort: a socket we are abandoning must never throw into the vote path.
      }
    }
  }

  private boolean race(
      DemoPoint point,
      long replyTimeoutNanos,
      int rung,
      RacingSourceFetcher fetcher,
      AttemptObserver observer,
      int width,
      ConcurrentHashMap<LeiosClosureSource, Attempt> inFlight,
      AbsentMemory absent,
      LeiosOfferBook offerBook,
      boolean offerExclusive,
      boolean offerOnly,
      LeiosClosureHedge hedge) {
    if (sources.isEmpty()) {
      return false; // peerless ring: nothing to dial, a miss (claimWave divides by the size)
    }
    long startNanos = System.nanoTime();
    List<Attempt> wave =
        claimWave(point, rung, width, inFlight, absent, offerBook, offerExclusive, offerOnly);
    if (wave.isEmpty()) {
      // Only reachable under offerOnly: nobody has offered this EB yet, so this rung deliberately
      // spends nothing and the ladder tries again. Returning early is not optional — the verdict
      // queue below is sized from the wave, and ArrayBlockingQueue(0) throws.
      return false;
    }
    boolean hedging = hedge.enabled();
    // HEDGE BOUND: at most one hedge per ring source, so a race never holds more than the wave
    // plus size() dials, and the queue below (one slot per attempt, plus one for the single
    // outstanding WAKE) can never fill. Nothing in the race can ever block on it.
    int maxHedges = hedging ? sources.size() : 0;
    ArrayBlockingQueue<Object> verdicts =
        new ArrayBlockingQueue<>(wave.size() + maxHedges + (hedging ? 1 : 0));
    List<Attempt> all = new ArrayList<>(wave);
    Set<LeiosClosureSource> tried = new LinkedHashSet<>();
    for (Attempt a : wave) {
      tried.add(a.source);
      start(a, point, rung, replyTimeoutNanos, fetcher, observer, inFlight, verdicts, absent);
    }
    // A closure offer for THIS point now wakes this race instead of waiting for the next rung.
    LeiosClosureHedge.LiveRace liveRace = hedging ? hedge.open(point, verdicts) : null;
    long hedgeNanos = hedge.hedgeMillis() * 1_000_000L;
    long nextHedge = hedging ? startNanos + hedgeNanos : Long.MAX_VALUE;
    int hedges = 0;
    int started = wave.size();
    int seen = 0;
    Attempt winner = null;
    try {
      long deadline = startNanos + Math.max(0, replyTimeoutNanos);
      while (seen < started) {
        long now = System.nanoTime();
        if (now - deadline >= 0) {
          break; // the rung's budget is spent; the stragglers are bounded by their own deadlines
        }
        boolean canHedge = hedges < maxHedges;
        if (canHedge && now - nextHedge >= 0) {
          // No winner after another hedge interval: ask ONE more source, the slow dials go on.
          nextHedge = now + hedgeNanos;
          Attempt h =
              claimHedge(
                  point, rung, width, inFlight, absent, offerBook, offerExclusive, offerOnly,
                  tried, false);
          if (h != null) {
            hedges++;
            started++;
            hedge.started(false);
            launchHedge(h, false, all, tried, point, rung, replyTimeoutNanos, fetcher, observer,
                inFlight, verdicts, absent);
          }
          continue;
        }
        // nextHedge is in the future here whenever it is read, so the wait is never negative and
        // the loop never spins; with the hedge bound reached only the deadline is left.
        long wait = canHedge ? Math.min(deadline - now, nextHedge - now) : deadline - now;
        Object item = verdicts.poll(wait, TimeUnit.NANOSECONDS);
        if (item == null) {
          continue; // the deadline or the next hedge tick; the loop head decides which
        }
        if (item == LeiosClosureHedge.WAKE) {
          // Closure offers that arrived mid-race: each such peer joins now, once per race.
          for (LeiosClosureSource offerer : liveRace.take()) {
            if (hedges >= maxHedges || tried.contains(offerer)) {
              continue;
            }
            Attempt j = claimOne(offerer, inFlight);
            if (j != null) {
              hedges++;
              started++;
              hedge.started(true);
              launchHedge(j, true, all, tried, point, rung, replyTimeoutNanos, fetcher,
                  observer, inFlight, verdicts, absent);
            }
          }
          continue;
        }
        seen++;
        Attempt verdict = (Attempt) item;
        if (verdict.held) {
          winner = verdict;
          break;
        }
      }
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt(); // close()/shutdown — the puller's loop exits next
      hedge.close(liveRace, false);
      all.forEach(Attempt::cancel);
      return false;
    }
    hedge.close(liveRace, winner != null);
    if (winner != null) {
      // We have the closure. Every other connection is now pure waste — close them at once
      // rather than paying their reply deadline (and, on a dead peer, their connect deadline).
      all.forEach(Attempt::cancel);
      absent.forget(point); // this ladder is done; nothing will consult its absent set again
      if (!ClosurePullTimers.PATH_RACE.equals(winner.path)) {
        hedge.won(
            point,
            winner.source,
            ClosurePullTimers.PATH_JOIN.equals(winner.path),
            (System.nanoTime() - startNanos) / 1_000_000L);
      }
    }
    return winner != null;
  }

  /** Start one hedge or join attempt and add it to the race's bookkeeping. */
  private void launchHedge(
      Attempt a,
      boolean joined,
      List<Attempt> all,
      Set<LeiosClosureSource> tried,
      DemoPoint point,
      int rung,
      long replyTimeoutNanos,
      RacingSourceFetcher fetcher,
      AttemptObserver observer,
      ConcurrentHashMap<LeiosClosureSource, Attempt> inFlight,
      ArrayBlockingQueue<Object> verdicts,
      AbsentMemory absent) {
    a.path = joined ? ClosurePullTimers.PATH_JOIN : ClosurePullTimers.PATH_HEDGE;
    all.add(a);
    tried.add(a.source);
    start(a, point, rung, replyTimeoutNanos, fetcher, observer, inFlight, verdicts, absent);
  }

  /** Run {@code a} on its own virtual thread; its verdict lands on {@code verdicts}. */
  private void start(
      Attempt a,
      DemoPoint point,
      int rung,
      long replyTimeoutNanos,
      RacingSourceFetcher fetcher,
      AttemptObserver observer,
      ConcurrentHashMap<LeiosClosureSource, Attempt> inFlight,
      ArrayBlockingQueue<Object> verdicts,
      AbsentMemory absent) {
    Thread t =
        Thread.ofVirtual()
            .name("leios-closure-race-" + point.slot() + "-" + a.source.host())
            // WS78: part of the node-wide closure puller: an Error halts the node.
            .uncaughtExceptionHandler(NodeFatal.HANDLER)
            .unstarted(
                () ->
                    runAttempt(
                        a, point, rung, replyTimeoutNanos, fetcher, observer, inFlight, verdicts,
                        absent));
    a.thread = t; // assigned BEFORE start, so cancel() can never miss the interrupt
    t.start();
  }

  /**
   * The next source a hedge may add to a running race, claimed, or {@code null} when none is
   * eligible now. Never a source this race already asked ({@code tried}), and never one with a dial
   * in flight elsewhere (the one-dial-per-source bound holds for hedges too).
   *
   * <p>Order and eligibility follow {@link #claimWave}: closure-offerers first, including offers
   * that arrived after the wave was composed. Under {@link #OFFER_EXCLUSIVE_PROPERTY} a known
   * closure offer makes everyone else contention, so nothing else is added. Then body-offerers;
   * under {@link #OFFER_ONLY_PROPERTY} nothing beyond them. Then the blind halves: fresh sources in
   * the rung's rotation, then those that already said absent. Which CONNECTION carries the dial is
   * not decided here: the fetcher uses a peer's intake link only when that peer offered the
   * complete closure ({@link LeiosFetchLinks}), so a hedge to anyone else is a fresh dial.
   */
  private Attempt claimHedge(
      DemoPoint point,
      int rung,
      int width,
      ConcurrentHashMap<LeiosClosureSource, Attempt> inFlight,
      AbsentMemory absent,
      LeiosOfferBook offerBook,
      boolean offerExclusive,
      boolean offerOnly,
      Set<LeiosClosureSource> tried,
      boolean closureOnly) {
    List<LeiosClosureSource> closureOfferers =
        offerBook == null ? List.of() : offerBook.closureOfferers(point);
    Attempt a = claimFirst(closureOfferers, tried, inFlight);
    if (a != null || closureOnly || (offerExclusive && !closureOfferers.isEmpty())) {
      return a;
    }
    if (offerBook != null) {
      a = claimFirst(offerBook.bodyOfferers(point), tried, inFlight);
      if (a != null) {
        return a;
      }
    }
    if (offerOnly) {
      return null;
    }
    Set<LeiosClosureSource> saidAbsent = absent.forPoint(point);
    int n = sources.size();
    int base = (int) Math.floorMod((long) rung * width, n);
    List<LeiosClosureSource> fresh = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      LeiosClosureSource source = sources.get((base + i) % n);
      if (!saidAbsent.contains(source)) {
        fresh.add(source);
      }
    }
    a = claimFirst(fresh, tried, inFlight);
    return a != null ? a : claimFirst(new ArrayList<>(saidAbsent), tried, inFlight);
  }

  /** Claim the first of {@code candidates} this race has not tried and nobody is dialling. */
  private static Attempt claimFirst(
      List<LeiosClosureSource> candidates,
      Set<LeiosClosureSource> tried,
      ConcurrentHashMap<LeiosClosureSource, Attempt> inFlight) {
    for (LeiosClosureSource source : candidates) {
      if (!tried.contains(source)) {
        Attempt a = claimOne(source, inFlight);
        if (a != null) {
          return a;
        }
      }
    }
    return null;
  }

  /** Claim {@code source} for one dial; {@code null} if it is dialling already. */
  private static Attempt claimOne(
      LeiosClosureSource source, ConcurrentHashMap<LeiosClosureSource, Attempt> inFlight) {
    Attempt attempt = new Attempt(source, inFlight);
    return inFlight.putIfAbsent(source, attempt) == null ? attempt : null;
  }

  /**
   * Compose one rung's wave: first the peers that OFFERED this EB (closure-offerers, then
   * body-offerers, from {@link LeiosOfferBook}), then — for whatever width is left — half RE-DIALS
   * of sources that already answered absent for this EB and half FRESH sources this EB has not
   * asked yet.
   *
   * <p>The offer term ranks first because it is the only term backed by evidence about THIS peer
   * and THIS EB: the two halves below both reason about peers whose state we do not know. With no
   * book, or an empty one, the term is empty and the composition is exactly what it was before the
   * offer graph existed.
   *
   * <p>Both halves answer a different question, and both are live. A fresh source might already
   * hold the EB — we have simply never asked it. An absent source has told us it does not, but
   * that answer expires: availability is monotone in time, so the peer that said no a second ago
   * is the one whose answer is most likely to have changed. Rotating onto fresh peers alone spent
   * every rung on the first question and never revisited the second, which is why 148 absent
   * answers produced zero later successes from the same peer.
   *
   * <p>The split is deliberately even rather than weighted, because we have no evidence yet on
   * which half pays. Redial has NEVER been tried in production, so its yield is unmeasured; the
   * even split makes the comparison observable in the attempt log rather than assuming an answer.
   * {@link #REDIAL_NUMERATOR}/{@link #REDIAL_DENOMINATOR} exist so that comparison can move it.
   *
   * <p>Neither half is allowed to starve the other: an unfilled redial quota is given to fresh
   * sources and vice versa, so a wave is always as wide as the ring allows. Ordering within the
   * fresh half still rotates by rung, preserving the old spread across the source list.
   *
   * <p><b>Saturation fallback.</b> If every source is busy, the rung still dials its nominal
   * rotating source, unclaimed — dialling is monotone in TIME (measured magic-164: 0.3-12.8%
   * SERVED at announce+0..1 s rising to 76-91% at +2..4 s), so a rung that dialled NOTHING because
   * an earlier rung's sockets are still winding down would be strictly worse than the one-per-rung
   * ladder this replaces. The ceiling stays hard: {@link #size()} claimed dials plus at most one
   * fallback per concurrent rung, and concurrent rungs are capped by {@code
   * LeiosClosurePuller.MAX_CONCURRENT_PULLS}.
   */
  private List<Attempt> claimWave(
      DemoPoint point,
      int rung,
      int width,
      ConcurrentHashMap<LeiosClosureSource, Attempt> inFlight,
      AbsentMemory absent,
      LeiosOfferBook offerBook,
      boolean offerExclusive,
      boolean offerOnly) {
    int n = sources.size();
    if (n == 0) {
      return List.of(); // peerless ring: no wave to claim; the caller reports the miss
    }
    Set<LeiosClosureSource> saidAbsent = absent.forPoint(point);
    int redialQuota = saidAbsent.isEmpty() ? 0 : (width * REDIAL_NUMERATOR) / REDIAL_DENOMINATOR;
    List<Attempt> wave = new ArrayList<>(width);

    // OFFER TERMS, ahead of both halves below. An offerer is not a guess: under the upstream
    // contract a peer emits BlockTxsOffer only once its own closure completed and BlockOffer only
    // after inserting the body, so these are peers that told us they hold what we are about to
    // ask for. Both halves below answer questions about peers we know nothing about for this EB;
    // this one asks the peers we DO know something positive about. Closure-offerers first (they
    // announced completeness), then body-offerers (the closure usually follows within ~1 s).
    //
    // An empty (or absent) book contributes nothing, so the composition below is untouched — that
    // is the rollback, and it is what the "empty book reproduces today's wave" test pins.
    if (offerBook != null) {
      claimOfferers(offerBook.closureOfferers(point), wave, width, inFlight);
      // OFFER-EXCLUSIVE. A BlockTxsOffer is upstream's statement that the peer's own closure
      // COMPLETED, so once one arrives the remaining width buys nothing and costs contention:
      // measured on magic-164 (2026-09-04) the ring answered EB_ABSENT 7083 times against SERVED
      // 845 -- 8.4 wasted dials per useful one, racing the dial that will actually answer for the
      // same sockets. Only a CLOSURE offer earns this; a bare body offer says the body was
      // inserted while the closure may still be assembling, so it keeps the blind halves below.
      // `wave` may still be empty here if the offerer is already dialling on a concurrent rung --
      // fall through in that case, or the rung would dial nothing at all.
      if (offerExclusive && !wave.isEmpty()) {
        return wave;
      }
      claimOfferers(offerBook.bodyOfferers(point), wave, width, inFlight);
      if (offerOnly) {
        return wave; // possibly EMPTY: no offer means no dial, and the rung costs nothing
      }
    }
    if (offerOnly) {
      return wave; // no book at all under offerOnly is the same statement: nobody offered
    }

    // Re-dial half: oldest absent answer first — it has had the longest to become true.
    for (LeiosClosureSource source : saidAbsent) {
      if (wave.size() >= redialQuota) {
        break;
      }
      claim(source, inFlight, wave);
    }

    // Fresh half: rotate by rung as before, skipping anything already asked for THIS EB.
    int base = (int) Math.floorMod((long) rung * width, n);
    for (int i = 0; i < n && wave.size() < width; i++) {
      LeiosClosureSource source = sources.get((base + i) % n);
      if (saidAbsent.contains(source)) {
        continue; // belongs to the redial half; do not spend a fresh slot on it
      }
      claim(source, inFlight, wave);
    }

    // Neither half starves the other: if fresh ran out, let re-dials take the remaining width.
    for (LeiosClosureSource source : saidAbsent) {
      if (wave.size() >= width) {
        break;
      }
      claim(source, inFlight, wave);
    }

    if (wave.isEmpty()) {
      wave.add(new Attempt(sources.get(base), null)); // saturated — never dial nothing
    }
    return wave;
  }

  /**
   * Claim as many of {@code offerers} as the wave still has room for, in offer order (earliest
   * offer first — that peer has held it longest). Skips anything already dialling: the
   * one-dial-per-source rule is what bounds the racer's socket count, and an offerer is not exempt
   * from it.
   */
  private static void claimOfferers(
      List<LeiosClosureSource> offerers,
      List<Attempt> wave,
      int width,
      ConcurrentHashMap<LeiosClosureSource, Attempt> inFlight) {
    for (LeiosClosureSource source : offerers) {
      if (wave.size() >= width) {
        return;
      }
      claim(source, inFlight, wave);
    }
  }

  /** Claim {@code source} for one dial and add its attempt to {@code wave}; false if taken. */
  private static boolean claim(
      LeiosClosureSource source,
      ConcurrentHashMap<LeiosClosureSource, Attempt> inFlight,
      List<Attempt> wave) {
    Attempt attempt = claimOne(source, inFlight);
    if (attempt == null) {
      return false;
    }
    wave.add(attempt);
    return true;
  }

  private void runAttempt(
      Attempt a,
      DemoPoint point,
      int rung,
      long replyTimeoutNanos,
      RacingSourceFetcher fetcher,
      AttemptObserver observer,
      ConcurrentHashMap<LeiosClosureSource, Attempt> inFlight,
      ArrayBlockingQueue<Object> verdicts,
      AbsentMemory absent) {
    long startNanos = System.nanoTime();
    ClosurePullTimers.Pull pull = ClosurePullTimers.begin(a.path, rung, a.source, point);
    ClosureFetchOutcome outcome;
    try {
      outcome =
          ClosurePullTimers.within(
              pull, () -> fetcher.fetch(a.source, point, replyTimeoutNanos, a::register));
      if (outcome == null) {
        outcome = ClosureFetchOutcome.FETCH_FAILED; // contract violation, contained
      }
    } catch (RuntimeException contractViolation) {
      // The fetcher contract is never-throw. Containing it here is what keeps ONE bad source from
      // costing the whole race — the fault this class exists to fix.
      outcome = ClosureFetchOutcome.FETCH_FAILED;
    }
    boolean cancelled = a.settleAndWasCancelled();
    if (cancelled && !outcome.held()) {
      // WE ended this dial; whatever it reported afterwards is our teardown, not the peer's health.
      outcome = ClosureFetchOutcome.RACE_ABANDONED;
    }
    ClosurePullTimers.finish(pull, outcome);
    long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;
    if (outcome == ClosureFetchOutcome.EB_ABSENT) {
      // "Not yet" — remember it, because this is the source worth asking AGAIN a moment later.
      absent.record(point, a.source);
    }
    if (a.claimed) {
      a.releaseClaim(); // only the claimant releases the claim, and only once
    }
    try {
      observer.attempted(a.source, point, outcome, elapsedMillis);
    } catch (RuntimeException observerBug) {
      // Observability must never cost the race its verdict.
    }
    a.held = outcome.held();
    verdicts.offer(a); // read by the race for its verdict, and for which attempt won
  }

  private boolean attempt(
      LeiosClosureSource source,
      DemoPoint point,
      int rung,
      long replyTimeoutNanos,
      OutcomeSourceFetcher fetcher,
      AttemptObserver observer) {
    long startNanos = System.nanoTime();
    ClosurePullTimers.Pull pull =
        ClosurePullTimers.begin(ClosurePullTimers.PATH_ROTATE, rung, source, point);
    ClosureFetchOutcome outcome;
    try {
      outcome =
          ClosurePullTimers.within(pull, () -> fetcher.fetch(source, point, replyTimeoutNanos));
      if (outcome == null) {
        outcome = ClosureFetchOutcome.FETCH_FAILED; // contract violation, contained
      }
    } catch (RuntimeException contractViolation) {
      // The fetcher contract is never-throw. Containing it here is the whole point: the fault
      // this class exists to fix was one bad source ending the acquisition entirely.
      outcome = ClosureFetchOutcome.FETCH_FAILED;
    }
    ClosurePullTimers.finish(pull, outcome);
    long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;
    try {
      observer.attempted(source, point, outcome, elapsedMillis);
    } catch (RuntimeException observerBug) {
      // Observability must never cost the ladder its rung.
    }
    return outcome.held();
  }
}
