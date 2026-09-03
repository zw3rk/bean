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
 *       socket — never the standing notify stream.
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

  /** Path label prefix: throwaway-ladder rung {@code n} succeeded ({@code LADDER_<n>}). */
  public static final String PATH_LADDER_PREFIX = "LADDER_";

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

  /** Per-reply bound for in-window rungs — keeps a hung dial from eating the next rung's slot. */
  static final long IN_WINDOW_REPLY_TIMEOUT_NANOS = 1_500_000_000L;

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

  private volatile boolean closed;

  /** One scheduled defer/ladder: its stand-down latch + the virtual thread driving it. */
  private static final class Entry {
    final CountDownLatch standingTookOver = new CountDownLatch(1);
    volatile Thread thread;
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
    this.dialer = dialer;
    this.inWindowDialer = inWindowDialer == null ? dialer : inWindowDialer;
    this.store = store;
    this.running = running;
    this.deferMillis = deferMillis;
    this.rungOffsetsMillis = rungOffsetsMillis.clone();
    this.permits = new Semaphore(maxConcurrent);
  }

  /**
   * A hash-verified EB body just landed from a bare {@code BlockOffer} whose closure the store does
   * not hold: start defer-then-pull for it (idempotent per point — a re-offer while a defer/ladder
   * is live does not double-schedule).
   */
  public void ebOffered(DemoPoint point) {
    schedule(point, deferMillis);
  }

  /**
   * The peer sent {@code BlockTxsOffer} for {@code point}: the standing link pulls it (safe — the
   * offer implies the closure is held upstream), so a pending deferred ladder stands down. The
   * entry is removed HERE (not by the ladder thread) so a subsequent {@link #escalate} can always
   * re-schedule without racing the stand-down.
   */
  public void closureOffered(DemoPoint point) {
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

  /** Attach the acquisition-accounting listener ({@code null} restores the no-op). */
  public void setListener(AcquisitionListener listener) {
    this.listener = listener == null ? AcquisitionListener.NONE : listener;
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
    if (closed || !running.getAsBoolean() || store.hasTxs(point)) {
      return; // already complete / shutting down — nothing to acquire
    }
    Entry e = new Entry();
    if (pending.putIfAbsent(point, e) != null) {
      return; // a defer/ladder is already live for this point
    }
    e.thread =
        Thread.ofVirtual()
            .name("leios-closure-pull-" + point.slot())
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
          && e.standingTookOver.await(deferMillisForThis, TimeUnit.MILLISECONDS)) {
        // The peer offered the closure within the defer: the standing link pulls it (an on-offer
        // pull cannot hit the error-kill). A failed standing pull re-enters via escalate().
        return;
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
        if (closed || !running.getAsBoolean() || store.hasTxs(point)) {
          return; // landed elsewhere (a late offer pull, another path) — stop dialing
        }
        // Bounded concurrency: a burst of announcements never floods the upstream with dials.
        // A rung that cannot get a permit promptly is SKIPPED (the schedule stays honest).
        if (!permits.tryAcquire(PERMIT_WAIT_MILLIS, TimeUnit.MILLISECONDS)) {
          continue;
        }
        try {
          boolean inWindow = offsetMillis < IN_WINDOW_HORIZON_MILLIS;
          long replyTimeoutNanos =
              inWindow ? IN_WINDOW_REPLY_TIMEOUT_NANOS : SALVAGE_REPLY_TIMEOUT_NANOS;
          // In-window rungs race every source; salvage rungs rotate one per rung (see the fields).
          if ((inWindow ? inWindowDialer : dialer).pull(point, replyTimeoutNanos, rung)) {
            // Acquired on a throwaway connection — deposited at the standard populate point.
            // Report WHICH rung landed it, so a vote-ledger row can pinpoint acquisition timing.
            listener.closureAcquired(point, PATH_LADDER_PREFIX + rung);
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
        listener.ladderExhausted(point); // the NO_CLOSURE_LADDER_EXHAUSTED accounting event
      }
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt(); // close()/shutdown — exit quietly
    }
  }
}
