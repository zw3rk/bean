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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Isolated, deferred, front-loaded <b>closure acquisition</b> for the standing EB follow — the
 * 2026-07-17 closure-loss RCA fix (see {@code
 * lode/reports/2026-07-18-upstream-leios-closure-error-kill.md}).
 *
 * <p><b>Why this exists.</b> The w27+ upstream offers an EB ({@code BlockOffer}) <em>before</em>
 * its own tx closure has completed ({@code missingEbTxs}, upstream {@code LeiosDemoLogic.hs:431}).
 * A {@code MsgLeiosBlockTxsRequest} naming any tx the upstream DB lacks hits Haskell {@code error
 * "Missing txBytes for offset …"} ({@code LeiosDemoLogic.hs:182}) — the exception kills the whole
 * connection (TCP reset), destroying the standing LeiosNotify stream riding the same link; after
 * reconnect the failed EB is never re-offered, so its closure is permanently lost (audited live: 89
 * resets : 89 closure failures, 1:1 — ~75% of announced closures lost; bean voted on ~31% of EBs).
 * The fix, owner-approved:
 *
 * <ol>
 *   <li><b>Defer-then-pull.</b> After a bare {@code BlockOffer}, wait {@link #DEFER_MILLIS} for the
 *       peer's {@code BlockTxsOffer} — its completeness signal. An offer implies the peer HOLDS the
 *       closure, so an on-offer pull on the standing link cannot hit the error; when the offer
 *       arrives in time, no throwaway connection is dialed at all.
 *   <li><b>Throwaway connections.</b> A proactive pull for a never-offered closure runs on its own
 *       short-lived connection to the same upstream, so an upstream error-kill costs one throwaway
 *       socket — never the standing notify stream. Since rc-2026w44 a pull from a peer that OFFERED
 *       the closure (so cannot error-kill) may reuse that peer's long-lived intake link instead,
 *       which upstream's egress scheduler ranks above a fresh connection ({@link LeiosFetchLinks});
 *       the throwaway dial stays the fallback.
 *   <li><b>Front-loaded retry ladder.</b> Rung offsets are shaped by the vote window (upstream
 *       {@code LeiosVoting.hs:84-91,170}: {@code lHdrWaitSlots=3}, {@code lVoteWindowSlots=4},
 *       TooLate iff {@code now > announce+7}; Leios-testnet slots are 1 s): the early rungs can
 *       still make the vote window, the late rungs salvage certify-at-child-slot + fold + serve.
 *       The ladder is bounded — a dead upstream never wedges anything and is never redialed
 *       unboundedly.
 * </ol>
 */
public final class LeiosClosurePuller implements AutoCloseable {

  private static final System.Logger LOG = System.getLogger(LeiosClosurePuller.class.getName());

  /**
   * Pulls the closure of {@code point} over a <b>fresh throwaway connection</b> (dial, handshake,
   * fetch, close). Returns {@code true} iff the closure is held in the store afterwards; must never
   * throw (an upstream error-kill is an expected outcome).
   */
  @FunctionalInterface
  public interface Dialer {
    boolean pull(DemoPoint point, long replyTimeoutNanos);

    /**
     * As above, additionally naming the <b>ladder rung</b> making the request. A multi-source
     * dialer uses it to pick which sources this rung asks: {@code
     * LeiosClosureSources.rotatingDialer} takes ONE per rung (the salvage policy), {@code
     * LeiosClosureSources.racingDialer} takes a rotating WAVE and races it (the in-window policy).
     * Either way the rung's wall-clock cost stays bounded and the front-loaded schedule stays
     * honest. Defaults to the rung-less form, which is correct for every single-source dialer.
     */
    default boolean pull(DemoPoint point, long replyTimeoutNanos, int attempt) {
      return pull(point, replyTimeoutNanos);
    }
  }

  /**
   * Pulls {@code point}'s closure from ONE <b>named</b> peer over a throwaway connection — the
   * offer-directed dial of {@link #offerDirected}. Same never-throw contract as {@link Dialer}.
   *
   * <p>A {@link Dialer} cannot express this: it owns the choice of peer (that is the whole point of
   * the rotating/racing policies), whereas here the peer is given — it is the one that just told us
   * it holds the closure.
   */
  @FunctionalInterface
  public interface DirectedDialer {
    boolean pull(DemoPoint point, LeiosClosureSource source, long replyTimeoutNanos);
  }

  /**
   * Observability seam for per-EB vote accounting: <b>which path acquired each closure, and which
   * ladders gave up</b>. Purely accounting — a listener must be cheap and never throw; it cannot
   * change the acquisition schedule. Paths reported here: {@code LADDER_<rung>} (a throwaway rung
   * succeeded, reported by this puller) and {@link #PATH_OFFER} (a standing-link on-offer pull
   * completed the closure — reported by {@code LeiosEbFollower}, which routes it through this
   * puller's listener so wiring attaches ONE listener). The defer stand-down itself is not an
   * acquisition and is never reported.
   */
  public interface AcquisitionListener {
    /** The closure of {@code point} is now held; {@code path} names the acquiring path. */
    default void closureAcquired(DemoPoint point, String path) {}

    /** Every ladder rung was tried and the closure is still absent (the give-up). */
    default void ladderExhausted(DemoPoint point) {}

    /** The no-op default. */
    AcquisitionListener NONE = new AcquisitionListener() {};
  }

  /** Path label: the standing link pulled the closure after the peer's {@code BlockTxsOffer}. */
  public static final String PATH_OFFER = "OFFER";

  /** Path label: the legacy inline standing-link pull (puller-less callers) completed it. */
  public static final String PATH_STANDING = "STANDING";

  /**
   * Path label prefix: a <b>BLIND</b> throwaway-ladder rung {@code n} succeeded ({@code
   * LADDER_<n>}) — no peer had offered this point when the rung composed its wave.
   */
  public static final String PATH_LADDER_PREFIX = "LADDER_";

  /**
   * Path label prefix: an <b>offer-informed</b> ladder rung {@code n} succeeded ({@code
   * OFFERED_<n>}) — the offer book held at least one offerer for this point when the rung composed
   * its wave, so the wave led with peers that had announced possession.
   *
   * <p>Splitting the label is what makes the blind fallback measurable instead of assumed: the
   * design keeps blind rungs deliberately (absence of an offer is evidence about OUR subscription
   * set, not about the network), so the yield of each policy has to be readable separately in the
   * vote ledger and the fetch journal. Expected signature if the offer graph works: {@code
   * EB_ABSENT} collapses on {@code OFFERED_*} rows and survives on {@code LADDER_*} ones.
   */
  public static final String PATH_OFFERED_PREFIX = "OFFERED_";

  /**
   * Path label: a closure OFFER arrived and we dialled that exact peer at once ({@link
   * #offerDirected}), instead of waiting for the next rung to poll a rotating window.
   */
  public static final String PATH_OFFER_DIRECTED = "OFFER_DIRECTED";

  /**
   * How long a bare BlockOffer waits for the peer's BlockTxsOffer before the throwaway ladder
   * engages. The budget: the offer arrives ≈ the announce slot {@code aw}; the vote window is
   * {@code [aw+3, aw+7]} (1 s slots), so a 2 s defer still leaves the first three ladder rungs
   * (+0/+1/+2 s ⇒ dials at ≈ aw+2/aw+3/aw+4) inside the window with ≥1.5 s margin each.
   *
   * <p>Operator-tunable: {@code LeiosEbFollower} reads {@code
   * -Dcardano.bean.leios.closure.deferMillis} for the production puller, falling back to this
   * default on a missing/malformed value (see {@code LeiosEbFollower#resolveDeferMillis}).
   */
  static final long DEFER_MILLIS = 2_000;

  /**
   * Ladder rung offsets (ms from ladder start, i.e. from defer expiry). Front-loaded: the first
   * three can still make the vote window (see {@link #DEFER_MILLIS}); +5 s is marginal (≈ aw+7, the
   * deadline slot itself); +15/+30 s salvage certify-at-child (the cert gap is &gt;10 slots) + fold
   * + serve. After the last rung the puller gives up — never unbounded.
   *
   * <p>Operator-tunable: {@code LeiosEbFollower} reads {@code
   * -Dcardano.bean.leios.closure.rungsMillis} (a comma list) for the production puller, falling
   * back to this default on a missing/malformed value (see {@code
   * LeiosEbFollower#resolveRungOffsetsMillis}).
   */
  static final long[] RUNG_OFFSETS_MILLIS = {0, 1_000, 2_000, 5_000, 15_000, 30_000};

  /** Rungs starting before this offset use the tight in-window per-reply bound. */
  static final long IN_WINDOW_HORIZON_MILLIS = 3_000;

  /**
   * Default per-reply bound for in-window rungs — keeps a hung dial from eating the next rung's
   * slot. Operator-tunable through {@link LeiosClosureHedge#IN_WINDOW_REPLY_MS_PROPERTY}, which
   * {@code LeiosEbFollower} reads for the production puller ({@link #inWindowReplyNanos()}).
   */
  static final long IN_WINDOW_REPLY_TIMEOUT_NANOS =
      LeiosClosureHedge.DEFAULT_IN_WINDOW_REPLY_MILLIS * 1_000_000L;

  /** Per-reply bound for salvage rungs (matches the WP9 targeted-fetch deadline). */
  static final long SALVAGE_REPLY_TIMEOUT_NANOS = 10_000_000_000L;

  /**
   * At most this many ladder <b>rungs</b> dialing at once (a burst of announcements is bounded).
   *
   * <p>With the in-window racing dialer one rung is a WAVE of connections, not one connection, and
   * a rung can return on its first success while its losers are still winding down — so this
   * permit no longer bounds sockets on its own. The socket bound is the racer's one-dial-per-source
   * rule ({@code LeiosClosureSources.racingDialer}), which caps the ladder at the configured source
   * count no matter how many rungs overlap.
   */
  static final int MAX_CONCURRENT_PULLS = 3;

  /** How long a ladder waits for a pull permit before skipping that rung (keeps timing honest). */
  private static final long PERMIT_WAIT_MILLIS = 250;

  private final Dialer dialer;

  /**
   * The dialer used for rungs inside {@link #IN_WINDOW_HORIZON_MILLIS} — the ones that can still
   * make the vote window. Production wires {@code LeiosClosureSources.racingDialer} here (every
   * source at once, first success wins) and leaves {@link #dialer} as the cheap one-source-per-rung
   * rotation for the salvage rungs, which have no schedule left to protect. Defaults to {@link
   * #dialer}, so a caller that never asked for a split policy behaves exactly as before.
   */
  private final Dialer inWindowDialer;

  private final LeiosRelayStore store;
  private final BooleanSupplier running;
  private final long deferMillis;
  private final long[] rungOffsetsMillis;
  private final Semaphore permits;

  /** The per-reply bound of in-window rungs and directed dials ({@link #inWindowReplyNanos()}). */
  private final long inWindowReplyNanos;

  /**
   * The hedge, when armed: the standing link's on-offer pull that has not finished within {@code
   * hedge.hedgeMillis()} starts the racing ladder beside it ({@link #hedgeStandingPull}). {@link
   * LeiosClosureHedge#OFF} (the default) never does.
   */
  private volatile LeiosClosureHedge hedge = LeiosClosureHedge.OFF;

  /**
   * Points with a live defer/ladder — one virtual thread each (cheap; EBs arrive at ~RB rate).
   * Keyed by {@link DemoPoint} (value-based equals over slot + hash). Mutable shared state,
   * confined to this class: entries are inserted by {@code putIfAbsent} (single scheduler per
   * point) and removed either by {@link #closureOffered} (stand-down) or by the ladder thread's
   * {@code finally} — both race-safe ({@code remove(key, value)}).
   */
  private final ConcurrentHashMap<DemoPoint, Entry> pending = new ConcurrentHashMap<>();

  /**
   * The acquisition-accounting listener (vote ledger). Volatile — set once at wiring, read by the
   * ladder threads; defaults to the no-op so the puller is inert without accounting.
   */
  private volatile AcquisitionListener listener = AcquisitionListener.NONE;

  /**
   * The offer book, when the offer graph is armed — read ONLY to label a rung {@code OFFERED_<n>}
   * vs {@code LADDER_<n>}. Null (the default) means every rung is labelled exactly as before.
   */
  private volatile LeiosOfferBook offerBook;

  /**
   * The directed dialer, when the offer graph is armed. Null (the default) makes {@link
   * #offerDirected} a no-op, so a caller that never armed it behaves exactly as before.
   */
  private volatile DirectedDialer directedDialer;

  /**
   * Points with a directed dial in flight — at most ONE at a time per point. Thirteen intake links
   * can each deliver a closure offer for the same EB within milliseconds; without this every one of
   * them would queue on the pull permits behind a dial that is already fetching the same bytes.
   * The first offerer dials; a later offerer only gets a turn if that dial finished without the
   * closure, which is exactly when a second peer is worth trying.
   */
  private final java.util.Set<DemoPoint> directedInFlight = ConcurrentHashMap.newKeySet();

  private volatile boolean closed;

  /** One scheduled defer/ladder: its stand-down latch + the virtual thread driving it. */
  private static final class Entry {
    final CountDownLatch standingTookOver = new CountDownLatch(1);

    /**
     * A hedge behind a running standing on-offer pull ({@link #hedgeStandingPull}): its wait is the
     * hedge interval, and the pull ending early either stands it down (held) or engages it now.
     */
    final boolean hedge;

    /** Set before the latch opens when the latch means "start the ladder now", not "stand down". */
    volatile boolean engageNow;

    volatile Thread thread;

    Entry(boolean hedge) {
      this.hedge = hedge;
    }
  }

  /** Production configuration — see the schedule constants above. */
  public LeiosClosurePuller(Dialer dialer, LeiosRelayStore store, BooleanSupplier running) {
    this(dialer, store, running, DEFER_MILLIS, RUNG_OFFSETS_MILLIS, MAX_CONCURRENT_PULLS);
  }

  /** Explicit defer/ladder/concurrency configuration (tests; future per-net tuning). */
  public LeiosClosurePuller(
      Dialer dialer,
      LeiosRelayStore store,
      BooleanSupplier running,
      long deferMillis,
      long[] rungOffsetsMillis,
      int maxConcurrent) {
    this(dialer, store, running, deferMillis, rungOffsetsMillis, maxConcurrent, null);
  }

  /**
   * As above with a distinct <b>in-window</b> dialer for the rungs that can still make the vote
   * window (offset &lt; {@link #IN_WINDOW_HORIZON_MILLIS}); {@code null} keeps {@code dialer} for
   * every rung. The puller owns the schedule, so the puller is what picks the policy — the {@link
   * Dialer} contract stays rung-index only.
   */
  public LeiosClosurePuller(
      Dialer dialer,
      LeiosRelayStore store,
      BooleanSupplier running,
      long deferMillis,
      long[] rungOffsetsMillis,
      int maxConcurrent,
      Dialer inWindowDialer) {
    this(
        dialer,
        store,
        running,
        deferMillis,
        rungOffsetsMillis,
        maxConcurrent,
        inWindowDialer,
        IN_WINDOW_REPLY_TIMEOUT_NANOS);
  }

  /**
   * As above with an explicit in-window per-reply bound ({@code inWindowReplyNanos}, from {@link
   * LeiosClosureHedge#IN_WINDOW_REPLY_MS_PROPERTY} in production); a non-positive value keeps
   * {@link #IN_WINDOW_REPLY_TIMEOUT_NANOS}.
   */
  public LeiosClosurePuller(
      Dialer dialer,
      LeiosRelayStore store,
      BooleanSupplier running,
      long deferMillis,
      long[] rungOffsetsMillis,
      int maxConcurrent,
      Dialer inWindowDialer,
      long inWindowReplyNanos) {
    this.dialer = dialer;
    this.inWindowDialer = inWindowDialer == null ? dialer : inWindowDialer;
    this.store = store;
    this.running = running;
    this.deferMillis = deferMillis;
    this.rungOffsetsMillis = rungOffsetsMillis.clone();
    this.permits = new Semaphore(maxConcurrent);
    this.inWindowReplyNanos =
        inWindowReplyNanos > 0 ? inWindowReplyNanos : IN_WINDOW_REPLY_TIMEOUT_NANOS;
  }

  /**
   * The per-reply bound in-window work uses: the racing rungs, the offer-directed dial, and (read
   * by {@code LeiosEbFollower}) the standing link's on-offer pull budget, so all three share one
   * notion of "in time".
   */
  public long inWindowReplyNanos() {
    return inWindowReplyNanos;
  }

  /** Arm the standing-pull hedge ({@code null} or {@link LeiosClosureHedge#OFF} disarms it). */
  public void armHedge(LeiosClosureHedge hedge) {
    this.hedge = hedge == null ? LeiosClosureHedge.OFF : hedge;
  }

  /**
   * The standing link is about to pull {@code point}'s closure after the peer's closure offer.
   * When hedging is armed, start the in-window race beside it if the pull has not completed the
   * closure within the hedge interval, instead of waiting for the pull's own reply bound.
   *
   * <p><b>Why.</b> The standing pull asks ONE peer and holds its request for up to {@link
   * #inWindowReplyNanos()}; traced live, such a pull sat on its first request for the full 1500
   * ms while another offerer could have served the whole closure in 437 ms. The race this starts
   * leads with every closure-offerer (each over its own intake link, which is safe: they offered
   * the complete closure) and hedges onward from there. The standing pull itself keeps running.
   *
   * <p>Call {@link #standingPullHeld} when the pull completed the closure and {@link #escalate}
   * when it did not: the first stands the hedge down, the second starts the race at once. Bounded
   * like every ladder: one entry, one virtual thread per point. A no-op when hedging is off, when
   * the closure is already held, or while a defer/ladder for the point is already live.
   */
  public void hedgeStandingPull(DemoPoint point) {
    LeiosClosureHedge armed = this.hedge;
    if (armed.enabled()) {
      schedule(point, armed.hedgeMillis(), true);
    }
  }

  /**
   * The standing on-offer pull completed the closure: a waiting hedge stands down. A hedge whose
   * race already started is not interrupted; its ladder sees the closure held and dials no further
   * rung (a later {@link #escalate} cannot re-arm it either: the closure is held).
   */
  public void standingPullHeld(DemoPoint point) {
    Entry e = pending.get(point);
    if (e != null && e.hedge && pending.remove(point, e)) {
      e.standingTookOver.countDown();
    }
  }

  /**
   * A hash-verified EB body just landed from a bare {@code BlockOffer} whose closure the store does
   * not hold: start defer-then-pull for it (idempotent per point — a re-offer while a defer/ladder
   * is live does not double-schedule).
   */
  public void ebOffered(DemoPoint point) {
    ClosureDeferProbe.noteOffer(point, deferMillis);
    schedule(point, deferMillis, false);
  }

  /**
   * The peer sent {@code BlockTxsOffer} for {@code point}: the standing link pulls it (safe — the
   * offer implies the closure is held upstream), so a pending deferred ladder stands down. The
   * entry is removed HERE (not by the ladder thread) so a subsequent {@link #escalate} can always
   * re-schedule without racing the stand-down.
   */
  public void closureOffered(DemoPoint point) {
    ClosureDeferProbe.noteTxsOffer(point);
    Entry e = pending.remove(point);
    if (e != null) {
      e.standingTookOver.countDown();
    }
  }

  /**
   * A standing-link on-offer pull finished WITHOUT completing the closure: engage the throwaway
   * ladder immediately (no defer — the offer signal was already consumed).
   */
  public void escalate(DemoPoint point) {
    Entry e = pending.get(point);
    if (e != null && e.hedge) {
      // A hedge is waiting behind the standing pull that just fell short: start its race now
      // rather than at the end of the hedge interval.
      e.engageNow = true;
      e.standingTookOver.countDown();
      return;
    }
    schedule(point, 0);
  }

  /**
   * Engage the ladder after {@code deferMillis}, for a trigger that is NOT a consumed offer.
   *
   * <p>An RB announcement says an EB was announced, not that any peer holds it yet. Measured on
   * magic-164 (2026-09-01), the first dial's SERVED rate depends on WHEN it fires and barely at all
   * on WHOM it asks: 0.3-12.8% at announce+0..1s rising to 76-91% at +2..4s, and the same curve
   * holds across every source. Reordering the ladder to lead with a peer that looked good early
   * changed nothing (5.9% SERVED) — that peer had only looked good because, as rung 2, it was
   * dialled a second later. Dialling before the EB exists returns EB_MISMATCH ("EB body served but
   * its hash does not match the announced point") and the retries then eat the announce+7 vote
   * deadline.
   *
   * <p>{@code deferMillis <= 0} is exactly {@link #escalate(DemoPoint)} — runDeferThenLadder
   * already guards the wait on {@code > 0}, so no clamp is needed here.
   */
  public void escalateAfter(DemoPoint point, long deferMillis) {
    schedule(point, deferMillis);
  }

  /** The hedge, when armed (tests/ops). */
  LeiosClosureHedge hedge() {
    return hedge;
  }

  /** Attach the acquisition-accounting listener ({@code null} restores the no-op). */
  public void setListener(AcquisitionListener listener) {
    this.listener = listener == null ? AcquisitionListener.NONE : listener;
  }

  /**
   * Arm the offer graph on this puller: {@code book} splits the rung labels ({@code OFFERED_<n>}
   * vs {@code LADDER_<n>}) and {@code dialer} enables {@link #offerDirected}. Either may be
   * {@code null}; both null is the unarmed default and reproduces the pre-offer-graph behaviour
   * exactly. Called once at wiring, before any offer can arrive.
   */
  public void armOfferGraph(LeiosOfferBook book, DirectedDialer dialer) {
    this.offerBook = book;
    this.directedDialer = dialer;
  }

  /**
   * A peer just offered the COMPLETE CLOSURE of {@code point}: dial THAT peer, now.
   *
   * <p>This is the piece that turns an offer from a poll result into an event. The ladder's rungs
   * fire on a fixed schedule against a rotating window of the configured ring; an offer names a
   * peer that has already inserted the closure, so waiting for the next rung spends the vote window
   * on a guess when the answer is in hand. Measured on magic-164, {@code seen2closure} sat at a p50
   * of ~2650 ms against a 4000 ms window; a directed dial costs (offer latency + 1 RTT + transfer).
   *
   * <p>Bounded by the same permit semaphore as the ladder rungs, and by one dial per point at a
   * time ({@link #directedInFlight}), so an EB offered by all thirteen intake links still costs one
   * throwaway socket. A pending defer/ladder is NOT stood down: the ladder thread re-checks {@code
   * store.hasTxs} before every rung, so a landed directed dial removes its next rung on its own —
   * and if the directed dial fails, the ladder is still armed as the fallback it was.
   *
   * <p>No-op when the offer graph is unarmed, when the closure is already held, or when the puller
   * is shutting down.
   */
  public void offerDirected(DemoPoint point, LeiosClosureSource source) {
    DirectedDialer dialer = this.directedDialer;
    if (dialer == null
        || point == null
        || source == null
        || closed
        || !running.getAsBoolean()
        || store.hasTxs(point)) {
      return;
    }
    if (!directedInFlight.add(point)) {
      return; // another offerer's dial for this point is already in flight
    }
    Thread.ofVirtual()
        .name("leios-closure-offered-" + point.slot())
        // WS78: the puller is node-wide work (it fills the shared closure store): an Error halts.
        .uncaughtExceptionHandler(NodeFatal.HANDLER)
        .start(
            () -> {
              try {
                runDirected(point, source, dialer);
              } finally {
                directedInFlight.remove(point);
              }
            });
  }

  /** One offer-directed dial: permit, re-check, dial, attribute. Never throws. */
  private void runDirected(DemoPoint point, LeiosClosureSource source, DirectedDialer dialer) {
    try {
      // The same permit the ladder rungs take, so an announcement burst cannot turn thirteen
      // intake links into thirteen concurrent fetches. A dial that cannot get a permit promptly is
      // dropped rather than queued: the ladder is still armed behind it.
      if (!permits.tryAcquire(PERMIT_WAIT_MILLIS, TimeUnit.MILLISECONDS)) {
        return;
      }
      try {
        if (closed || !running.getAsBoolean() || store.hasTxs(point)) {
          return;
        }
        ClosurePullTimers.Pull pull =
            ClosurePullTimers.begin(
                ClosurePullTimers.PATH_DIRECTED, ClosurePullTimers.NO_RUNG, source, point);
        boolean held =
            ClosurePullTimers.within(
                pull, () -> dialer.pull(point, source, inWindowReplyNanos));
        ClosurePullTimers.finish(pull, pull == null ? null : pull.reportedOr(held));
        if (held) {
          ClosureDeferProbe.noteAcquired(point, PATH_OFFER_DIRECTED);
          listener.closureAcquired(point, PATH_OFFER_DIRECTED);
        }
      } finally {
        permits.release();
      }
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt(); // close()/shutdown — exit quietly
    } catch (RuntimeException dialerBug) {
      // The dialer contract is never-throw; containing it here keeps one bad offer from costing
      // the intake loop that delivered it.
      LOG.log(
          System.Logger.Level.WARNING,
          "🌿 offer-directed dial to " + source + " for " + point + " threw: " + dialerBug);
    }
  }

  /** The attached listener — {@code LeiosEbFollower} reports its standing OFFER pulls here. */
  public AcquisitionListener listener() {
    return listener;
  }

  /** Points with a live defer/ladder (observability + tests). */
  public int pendingCount() {
    return pending.size();
  }

  /** Stops every live defer/ladder (interrupt); no new ones are accepted. */
  @Override
  public void close() {
    closed = true;
    pending
        .values()
        .forEach(
            e -> {
              Thread t = e.thread;
              if (t != null) {
                t.interrupt();
              }
            });
  }

  private void schedule(DemoPoint point, long deferMillisForThis) {
    schedule(point, deferMillisForThis, false);
  }

  private void schedule(DemoPoint point, long deferMillisForThis, boolean hedgeEntry) {
    if (closed || !running.getAsBoolean() || store.hasTxs(point) || store.isSettledEmpty(point)) {
      return; // already complete (or settled empty) / shutting down — nothing to acquire
    }
    Entry e = new Entry(hedgeEntry);
    if (pending.putIfAbsent(point, e) != null) {
      return; // a defer/ladder is already live for this point
    }
    e.thread =
        Thread.ofVirtual()
            .name("leios-closure-pull-" + point.slot())
            .uncaughtExceptionHandler(NodeFatal.HANDLER)
            .start(
                () -> {
                  try {
                    runDeferThenLadder(point, e, deferMillisForThis);
                  } finally {
                    pending.remove(point, e); // no-op if closureOffered already removed it
                  }
                });
  }

  /**
   * The per-EB acquisition plan: (defer for the peer's completeness signal) → the front-loaded
   * throwaway ladder. Rung offsets are measured from the LADDER start (defer expiry), and a slow
   * dial simply eats into the next rung's wait (never re-anchors the schedule) — so the shape stays
   * front-loaded in wall-clock terms.
   */
  private void runDeferThenLadder(DemoPoint point, Entry e, long deferMillisForThis) {
    try {
      if (deferMillisForThis > 0
          && e.standingTookOver.await(deferMillisForThis, TimeUnit.MILLISECONDS)
          && !e.engageNow) {
        // The peer offered the closure within the defer: the standing link pulls it (an on-offer
        // pull cannot hit the error-kill). A failed standing pull re-enters via escalate().
        return;
      }
      // A hedge whose interval ran out while the standing pull was still going: the race starts
      // beside it. (engageNow means the pull already fell short — the old escalate, not a hedge.)
      boolean standingHedge = e.hedge && !e.engageNow;
      if (standingHedge) {
        if (closed || !running.getAsBoolean() || store.hasTxs(point)) {
          return;
        }
        hedge.standingHedged();
      }
      long t0 = System.nanoTime();
      for (int rung = 0; rung < rungOffsetsMillis.length; rung++) {
        long offsetMillis = rungOffsetsMillis[rung];
        if (closed || !running.getAsBoolean()) {
          return;
        }
        long waitMillis = offsetMillis - (System.nanoTime() - t0) / 1_000_000;
        if (waitMillis > 0) {
          Thread.sleep(waitMillis);
        }
        if (closed
            || !running.getAsBoolean()
            || store.hasTxs(point)
            || store.isSettledEmpty(point)) {
          return; // landed elsewhere (a late offer pull, another path) — stop dialing
        }
        // Bounded concurrency: a burst of announcements never floods the upstream with dials.
        // A rung that cannot get a permit promptly is SKIPPED (the schedule stays honest).
        if (!permits.tryAcquire(PERMIT_WAIT_MILLIS, TimeUnit.MILLISECONDS)) {
          continue;
        }
        try {
          boolean inWindow = offsetMillis < IN_WINDOW_HORIZON_MILLIS;
          long replyTimeoutNanos = inWindow ? inWindowReplyNanos : SALVAGE_REPLY_TIMEOUT_NANOS;
          // Read the book BEFORE the dial: that is the state claimWave composed this rung's wave
          // from, so the label describes the policy that actually ran. Unarmed ⇒ always LADDER_.
          LeiosOfferBook book = this.offerBook;
          String pathPrefix =
              book != null && book.hasOfferer(point) ? PATH_OFFERED_PREFIX : PATH_LADDER_PREFIX;
          // In-window rungs race every source; salvage rungs rotate one per rung (see the fields).
          if ((inWindow ? inWindowDialer : dialer).pull(point, replyTimeoutNanos, rung)) {
            // Acquired on a throwaway connection — deposited at the standard populate point.
            // Report WHICH rung landed it, so a vote-ledger row can pinpoint acquisition timing,
            // and WHETHER it was offer-informed, so the blind fallback's yield is measured rather
            // than assumed (see PATH_OFFERED_PREFIX).
            ClosureDeferProbe.noteAcquired(point, pathPrefix + rung);
            listener.closureAcquired(point, pathPrefix + rung);
            if (standingHedge) {
              hedge.standingHedgeWon();
            }
            return;
          }
        } finally {
          permits.release();
        }
      }
      if (!store.hasTxs(point)) {
        LOG.log(
            System.Logger.Level.WARNING,
            "🌿 closure ladder exhausted for "
                + point
                + " — giving up (the targeted CertRB fetch remains as a backstop)");
        ClosureDeferProbe.noteExhausted(point);
        listener.ladderExhausted(point); // the NO_CLOSURE_LADDER_EXHAUSTED accounting event
      }
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt(); // close()/shutdown — exit quietly
    }
  }
}
