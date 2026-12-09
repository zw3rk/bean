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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * <b>Hedged in-window closure acquisition</b>: while a point's closure is still being fetched,
 * every {@link #hedgeMillis()} without a result add ONE more source, and let a closure offer that
 * arrives mid-race join it at once.
 *
 * <p><b>Why (magic-164, one hour, 144 EBs).</b> One 384-tx request (~500 KB) took p50 63 ms but p99
 * 1061 ms, and 106 requests stalled until the 1.5 s in-window reply bound ("mux channel 19
 * receiveItem timed out after 1500ms"). 17 of 144 EBs hit at least one such stall, and 5 of the 10
 * EBs whose closure landed after the vote window opened lost 1-1.5 s to it. A traced EB: a closure
 * offer at announce+1.3 s, the standing link's on-offer pull to that one peer sat on its first
 * request for the full 1500 ms, and only after that stall did a ladder rung ask another peer, which
 * served all 1533 txs in 437 ms. The wave of a rung was fixed when the rung started, so neither a
 * second offerer nor an offer arriving mid-rung could help until the next rung, a second later.
 *
 * <p>A stall is a property of one peer at one moment, not of the closure. Asking a second peer
 * after a short wait, while the first request keeps running, turns the tail into roughly {@code
 * hedgeMillis} plus the second peer's ordinary latency. The slow request is kept: it may still be
 * the first to finish, and cancelling it would only throw that chance away.
 *
 * <p>This class holds the two knobs, the registry of live races (so a closure offer can find the
 * race for its point), and the counters. It never dials: {@link LeiosClosureSources} adds hedge
 * attempts to its race, and {@link LeiosClosurePuller} starts the race early when the standing
 * link's on-offer pull has not finished within {@link #hedgeMillis()}.
 *
 * <p><b>Rollback.</b> {@code -D}{@value #HEDGE_MS_PROPERTY}{@code =0} disables hedging: no hedge
 * attempt, no join, no early race; the race waits exactly as before and every late offer goes to
 * the offer-directed dial as before.
 */
public final class LeiosClosureHedge {

  private static final System.Logger LOG = System.getLogger(LeiosClosureHedge.class.getName());

  /** How long an in-window acquisition may go without a result before one more source is asked. */
  public static final String HEDGE_MS_PROPERTY = "cardano.bean.leios.closure.hedgeMs";

  /**
   * Default hedge interval. Measured successful requests: p50 63 ms, p90 357 ms. 250 ms is past
   * most healthy replies, so a hedge is rarely spent on a peer that was about to answer, and still
   * far inside the 1500 ms stall it is meant to cut short.
   */
  public static final long DEFAULT_HEDGE_MILLIS = 250;

  /**
   * The per-reply bound for in-window pulls: the racing rungs, the offer-directed dial and the
   * standing link's on-offer pull budget. Default {@value #DEFAULT_IN_WINDOW_REPLY_MILLIS} ms, the
   * value before this property existed. Hedging does not need it lower: a slow request keeps
   * running beside the hedge and may still win.
   */
  public static final String IN_WINDOW_REPLY_MS_PROPERTY =
      "cardano.bean.leios.closure.inWindowReplyMs";

  /** Default in-window per-reply bound, ms ({@code LeiosClosurePuller.IN_WINDOW_REPLY_*}). */
  public static final long DEFAULT_IN_WINDOW_REPLY_MILLIS = 1_500;

  /** Hedging disabled: the old behaviour exactly. */
  public static final LeiosClosureHedge OFF = new LeiosClosureHedge(0);

  /** The queue item that wakes a race to read the offers that arrived for it. */
  static final Object WAKE = new Object();

  private final long hedgeMillis;

  /** The live in-window race per point (at most one: a point has one ladder at a time). */
  private final ConcurrentHashMap<DemoPoint, LiveRace> live = new ConcurrentHashMap<>();

  /** Where a closure offer goes when no race takes it: the offer-directed dial. */
  private volatile LeiosOfferBook.OfferListener fallback = LeiosOfferBook.OfferListener.NONE;

  private final AtomicLong hedges = new AtomicLong();
  private final AtomicLong hedgeWins = new AtomicLong();
  private final AtomicLong joins = new AtomicLong();
  private final AtomicLong joinWins = new AtomicLong();
  private final AtomicLong standingHedges = new AtomicLong();
  private final AtomicLong standingHedgeWins = new AtomicLong();

  /** {@code hedgeMillis <= 0} disables hedging. */
  public LeiosClosureHedge(long hedgeMillis) {
    this.hedgeMillis = Math.max(0, hedgeMillis);
  }

  /** The production hedge, from {@value #HEDGE_MS_PROPERTY}. */
  public static LeiosClosureHedge fromProperties() {
    return new LeiosClosureHedge(resolveHedgeMillis(System.getProperty(HEDGE_MS_PROPERTY)));
  }

  /**
   * A missing, non-numeric or negative value keeps {@link #DEFAULT_HEDGE_MILLIS}; {@code 0} is the
   * documented kill switch and is returned as-is. A typo costs the override, never the node.
   */
  static long resolveHedgeMillis(String value) {
    return resolveMillis(value, DEFAULT_HEDGE_MILLIS, 0);
  }

  /** The in-window per-reply bound in nanoseconds, from {@value #IN_WINDOW_REPLY_MS_PROPERTY}. */
  public static long inWindowReplyNanos() {
    return resolveInWindowReplyMillis(System.getProperty(IN_WINDOW_REPLY_MS_PROPERTY)) * 1_000_000L;
  }

  /**
   * A missing, non-numeric or non-positive value keeps {@link #DEFAULT_IN_WINDOW_REPLY_MILLIS}: a
   * zero bound would time every in-window request out at once.
   */
  static long resolveInWindowReplyMillis(String value) {
    return resolveMillis(value, DEFAULT_IN_WINDOW_REPLY_MILLIS, 1);
  }

  private static long resolveMillis(String value, long fallbackMillis, long min) {
    if (value != null) {
      try {
        long parsed = Long.parseLong(value.trim());
        if (parsed >= min) {
          return parsed;
        }
      } catch (NumberFormatException malformed) {
        // fall through to the default
      }
    }
    return fallbackMillis;
  }

  /** Whether hedging is on. */
  public boolean enabled() {
    return hedgeMillis > 0;
  }

  /** The hedge interval, ms; {@code 0} when disabled. */
  public long hedgeMillis() {
    return hedgeMillis;
  }

  /**
   * The offer-book listener for an armed follow: a closure offer joins the live race for its point
   * when there is one, and otherwise goes to {@code directed} (the offer-directed dial), exactly as
   * the book's listener did before. Disabled, this is {@code directed} itself.
   */
  public LeiosOfferBook.OfferListener offerListener(LeiosOfferBook.OfferListener directed) {
    LeiosOfferBook.OfferListener next =
        directed == null ? LeiosOfferBook.OfferListener.NONE : directed;
    if (!enabled()) {
      return next;
    }
    this.fallback = next;
    return (point, offerer) -> {
      if (!offerArrived(point, offerer)) {
        next.onClosureOffer(point, offerer);
      }
    };
  }

  /**
   * A peer offered the complete closure of {@code point}. Returns {@code true} iff a live race for
   * that point took the offer; the race then asks that peer at once unless it already did.
   */
  boolean offerArrived(DemoPoint point, LeiosClosureSource offerer) {
    if (!enabled() || point == null || offerer == null) {
      return false;
    }
    LiveRace race = live.get(point);
    return race != null && race.offer(offerer);
  }

  /**
   * Register the race for {@code point}; its offers wake {@code queue} with {@link #WAKE}. Returns
   * {@code null} when disabled.
   */
  LiveRace open(DemoPoint point, BlockingQueue<Object> queue) {
    if (!enabled()) {
      return null;
    }
    LiveRace race = new LiveRace(point, queue);
    live.put(point, race);
    return race;
  }

  /**
   * The race ended. Offers it took but never read go to the offer-directed dial, so an offer that
   * arrived in the instant the race was ending is never lost — unless the closure is already held.
   */
  void close(LiveRace race, boolean held) {
    if (race == null) {
      return;
    }
    live.remove(race.point, race);
    List<LeiosClosureSource> unread = race.closeAndDrain();
    if (held) {
      return;
    }
    for (LeiosClosureSource offerer : unread) {
      try {
        fallback.onClosureOffer(race.point, offerer);
      } catch (RuntimeException listenerBug) {
        LOG.log(
            System.Logger.Level.WARNING,
            "🌿 closure hedge: forwarding a late offer for "
                + race.point
                + " failed: "
                + listenerBug);
      }
    }
  }

  /** Live races (tests/ops). */
  int liveRaces() {
    return live.size();
  }

  /** A hedge attempt started ({@code joined}: an offer brought it, else the timer). */
  void started(boolean joined) {
    (joined ? joins : hedges).incrementAndGet();
  }

  /** A hedge attempt won its race. */
  void won(DemoPoint point, LeiosClosureSource source, boolean joined, long elapsedMillis) {
    (joined ? joinWins : hedgeWins).incrementAndGet();
    LOG.log(
        System.Logger.Level.INFO,
        "🌿 closure "
            + (joined ? "join" : "hedge")
            + " won "
            + point
            + " via "
            + source
            + " at +"
            + elapsedMillis
            + " ms | "
            + status());
  }

  /** The standing link's on-offer pull ran past the hedge interval: the race started early. */
  void standingHedged() {
    standingHedges.incrementAndGet();
  }

  /** A race started by {@link #standingHedged()} acquired the closure. */
  void standingHedgeWon() {
    standingHedgeWins.incrementAndGet();
  }

  /** One status fragment (ops/tests). */
  public String status() {
    return "closure-hedge: ms="
        + hedgeMillis
        + " hedges="
        + hedges.get()
        + " won="
        + hedgeWins.get()
        + " joins="
        + joins.get()
        + " join-won="
        + joinWins.get()
        + " standing="
        + standingHedges.get()
        + " standing-won="
        + standingHedgeWins.get();
  }

  /**
   * One live race's offer inbox. Guarded by its own monitor: intake loops add offers while the race
   * thread reads them. At most one {@link #WAKE} is queued at a time, so the race's queue (sized
   * for its attempts plus one) can never fill.
   */
  static final class LiveRace {
    final DemoPoint point;
    private final BlockingQueue<Object> queue;
    private final ArrayDeque<LeiosClosureSource> offers = new ArrayDeque<>();
    private boolean open = true;
    private boolean wakeQueued;

    LiveRace(DemoPoint point, BlockingQueue<Object> queue) {
      this.point = point;
      this.queue = queue;
    }

    /** Take an offer for this race; false once it closed. */
    synchronized boolean offer(LeiosClosureSource offerer) {
      if (!open) {
        return false;
      }
      offers.add(offerer);
      if (!wakeQueued) {
        wakeQueued = queue.offer(WAKE);
      }
      return true;
    }

    /** The offers since the last call (the race thread, on {@link #WAKE}). */
    synchronized List<LeiosClosureSource> take() {
      wakeQueued = false;
      List<LeiosClosureSource> out = new ArrayList<>(offers);
      offers.clear();
      return out;
    }

    private synchronized List<LeiosClosureSource> closeAndDrain() {
      open = false;
      List<LeiosClosureSource> out = new ArrayList<>(offers);
      offers.clear();
      return out;
    }
  }
}
