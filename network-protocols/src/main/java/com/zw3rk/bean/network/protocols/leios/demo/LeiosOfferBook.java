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

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * <b>Positive</b> per-(point, peer) provenance: who told us they hold an EB body, and who told us
 * they hold its complete tx closure.
 *
 * <p><b>Why this exists.</b> Until now the only per-(point, peer) record in the closure path was
 * NEGATIVE — {@code AbsentMemory}, which remembers who answered {@code EB_ABSENT}
 * ({@link LeiosClosureSources}). The ladder therefore had no way to prefer a peer that had
 * <em>announced possession</em>, and dialled a rotating window of the configured ring blind:
 * measured on magic-164, ~66% of in-window attempts came back {@code EB_ABSENT} in lockstep across
 * sources, because the dial TIME and not the peer decided the answer. An offer is the one signal
 * that inverts that: under the upstream contract a peer emits {@code MsgLeiosBlockOffer} only after
 * inserting the body and {@code MsgLeiosBlockTxsOffer} only once its own closure completed, so an
 * offerer is a peer that provably holds what we are about to ask for.
 *
 * <p>This class only REMEMBERS. It never dials, never fetches, and holds no connection: the two
 * consumers are {@link LeiosClosureSources#claimWave} (rank offerers ahead of the blind halves) and
 * {@link #setListener} (turn a closure offer into an immediate directed dial). An empty book is
 * therefore exactly today's behaviour — both consumers degrade to what they did before.
 *
 * <p>Bounded like {@code AbsentMemory}, scaled for two categories: at most {@link
 * #DEFAULT_MAX_TRACKED_POINTS} points in LRU order. An EB whose ladder has finished is never
 * consulted again, so evicting the least-recently-used point is free. Heap is kilobytes — a point
 * is 40 bytes and its two source sets hold references into the ring the resolver already built.
 *
 * <p>Thread-safe by one monitor: intake loops write from N connections while the ladder reads.
 */
public final class LeiosOfferBook {

  private static final System.Logger LOG = System.getLogger(LeiosOfferBook.class.getName());

  /**
   * Told, ONCE per (point, offerer), that a peer holds the complete closure of {@code point}.
   *
   * <p>This is the event seam that lets an offer trigger acquisition instead of waiting for the
   * next ladder rung to poll. A listener must be cheap and must never throw; a throw is contained
   * here so one bad consumer cannot cost the intake loop its connection.
   */
  @FunctionalInterface
  public interface OfferListener {
    void onClosureOffer(DemoPoint point, LeiosClosureSource offerer);

    /** The no-op default: the book records, nothing acts. */
    OfferListener NONE = (point, offerer) -> {};
  }

  /**
   * How many points the book remembers. Twice {@code AbsentMemory.MAX_TRACKED_POINTS} because this
   * book carries two categories per point and, unlike the absent set, is consulted for points whose
   * ladder has not started yet (an offer can arrive before the announcement is folded).
   */
  public static final int DEFAULT_MAX_TRACKED_POINTS = 128;

  private final int maxTrackedPoints;

  /** Per point: who offered the body, who offered the closure — each in first-offer order. */
  private static final class Offerers {
    final Set<LeiosClosureSource> body = new LinkedHashSet<>();
    final Set<LeiosClosureSource> closure = new LinkedHashSet<>();
  }

  /**
   * LRU by point (access-ordered, so a point the ladder is still consulting survives a burst of
   * fresh announcements). Guarded by this instance's monitor — {@code accessOrder=true} makes even
   * a read a structural modification, so every path below is synchronized.
   */
  private final Map<DemoPoint, Offerers> byPoint;

  private final AtomicLong bodyOffersRecorded = new AtomicLong();
  private final AtomicLong closureOffersRecorded = new AtomicLong();

  private volatile OfferListener listener = OfferListener.NONE;

  public LeiosOfferBook() {
    this(DEFAULT_MAX_TRACKED_POINTS);
  }

  /**
   * The intake-armed shared book, or {@code null} when the offer intake is off (today's default).
   * The single construction point for the live book: the fold stage builds it (so the
   * CertRB-backstop sweep and the closure-prefetch dial consult the same book the intake links
   * write), and the demo-wire boot hands that same instance to the EB-fetch follow and its
   * intakes. Reads both properties once per call, so callers share one decision.
   */
  public static LeiosOfferBook armedOrNull() {
    if (!Boolean.getBoolean(LeiosOfferIntake.INTAKE_PROPERTY)) {
      return null;
    }
    return new LeiosOfferBook(
        Integer.getInteger("cardano.bean.leios.offer.book.points", DEFAULT_MAX_TRACKED_POINTS));
  }

  public LeiosOfferBook(int maxTrackedPoints) {
    int cap = Math.max(1, maxTrackedPoints);
    this.maxTrackedPoints = cap;
    this.byPoint =
        new LinkedHashMap<>(cap, 0.75f, true) {
          @Override
          protected boolean removeEldestEntry(Map.Entry<DemoPoint, Offerers> eldest) {
            return size() > cap;
          }
        };
  }

  /** Attach the closure-offer listener ({@code null} restores the no-op). */
  public void setListener(OfferListener listener) {
    this.listener = listener == null ? OfferListener.NONE : listener;
  }

  /** A peer offered the BODY of {@code point} ({@code MsgLeiosBlockOffer}). */
  public void recordBody(DemoPoint point, LeiosClosureSource offerer) {
    if (point == null || offerer == null) {
      return;
    }
    synchronized (this) {
      if (byPoint.computeIfAbsent(point, k -> new Offerers()).body.add(offerer)) {
        bodyOffersRecorded.incrementAndGet();
      }
    }
  }

  /**
   * A peer offered the COMPLETE CLOSURE of {@code point} ({@code MsgLeiosBlockTxsOffer}), and — iff
   * this (point, offerer) pair is new — fire the listener.
   *
   * <p>Fire-once is per PAIR, not per point: a second peer offering the same closure is genuinely
   * new information (another peer we can dial when the first one lost its data or its socket), a
   * repeat from the same peer is not. Without the pair guard a reconnect's offer seed would
   * re-trigger a dial for every EB the peer still holds.
   *
   * <p>The listener runs OUTSIDE the monitor: it dials, and no lock of ours may be held across a
   * dial.
   */
  public void recordClosure(DemoPoint point, LeiosClosureSource offerer) {
    if (point == null || offerer == null) {
      return;
    }
    boolean firstFromThisPeer;
    synchronized (this) {
      Offerers offerers = byPoint.computeIfAbsent(point, k -> new Offerers());
      firstFromThisPeer = offerers.closure.add(offerer);
      if (firstFromThisPeer) {
        closureOffersRecorded.incrementAndGet();
      }
    }
    if (!firstFromThisPeer) {
      return;
    }
    try {
      listener.onClosureOffer(point, offerer);
    } catch (RuntimeException listenerBug) {
      // One consumer's fault must never cost an intake loop its connection.
      LOG.log(
          System.Logger.Level.WARNING,
          "🌿 offer-book listener failed for "
              + point
              + " from "
              + offerer
              + ": "
              + listenerBug);
    }
  }

  /** Peers that offered the complete closure of {@code point}, earliest offer first. */
  public synchronized List<LeiosClosureSource> closureOfferers(DemoPoint point) {
    Offerers offerers = point == null ? null : byPoint.get(point);
    return offerers == null ? List.of() : List.copyOf(offerers.closure);
  }

  /** Peers that offered the body of {@code point}, earliest offer first. */
  public synchronized List<LeiosClosureSource> bodyOfferers(DemoPoint point) {
    Offerers offerers = point == null ? null : byPoint.get(point);
    return offerers == null ? List.of() : List.copyOf(offerers.body);
  }

  /** Whether ANY peer has offered this point's body or closure — the rung-label predicate. */
  public synchronized boolean hasOfferer(DemoPoint point) {
    Offerers offerers = point == null ? null : byPoint.get(point);
    return offerers != null && !(offerers.body.isEmpty() && offerers.closure.isEmpty());
  }

  /**
   * Whether THIS peer has offered this point's body or closure — the per-dial policy split the
   * fetch journal stamps on every attempt, so an {@code EB_ABSENT} on an offered dial and one on a
   * blind dial are distinguishable rather than pooled.
   */
  public synchronized boolean hasOffered(DemoPoint point, LeiosClosureSource offerer) {
    Offerers offerers = point == null || offerer == null ? null : byPoint.get(point);
    return offerers != null
        && (offerers.closure.contains(offerer) || offerers.body.contains(offerer));
  }

  /**
   * Whether {@code offerer} offered the COMPLETE closure of {@code point}. Under the upstream
   * contract a {@code BlockTxsOffer} follows the peer's own closure completion, so it holds the
   * body and every tx: a request for them cannot hit {@code ExnLeiosUnknownBlockRequested} or
   * {@code ExnLeiosUnknownTxsRequested} ({@code OC@2416493b LeiosDemoLogic.hs:1950-1956}), which
   * end the whole connection. {@link LeiosFetchLinks} reuses a long-lived link only on this answer.
   */
  public synchronized boolean hasOfferedClosure(DemoPoint point, LeiosClosureSource offerer) {
    Offerers offerers = point == null || offerer == null ? null : byPoint.get(point);
    return offerers != null && offerers.closure.contains(offerer);
  }

  /** Drop everything remembered about {@code point} (its ladder is done). */
  public synchronized void forget(DemoPoint point) {
    byPoint.remove(point);
  }

  /**
   * AD111: points currently remembered that carry at least one closure offer — a gauge, so it
   * falls with {@link #forget} and LRU turnover and stays comparable to {@link #trackedPoints}.
   */
  public synchronized int pointsWithClosureOffer() {
    int n = 0;
    for (Offerers o : byPoint.values()) {
      if (!o.closure.isEmpty()) {
        n++;
      }
    }
    return n;
  }

  /** Points currently remembered (tests/ops). */
  public synchronized int trackedPoints() {
    return byPoint.size();
  }

  /**
   * Status-line fragment: how much offer information the intake links actually delivered. A
   * {@code closure-pts=0} here with a healthy node is the direct signature of starved intake — the
   * ladder is then dialling as blind as it did before this existed.
   */
  public String status() {
    return "offer-book: pts="
        + trackedPoints()
        + " body-offers="
        + bodyOffersRecorded.get()
        + " closure-offers="
        + closureOffersRecorded.get()
        + " closure-pts="
        + pointsWithClosureOffer();
  }
}
