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

import java.util.function.BooleanSupplier;

/**
 * Isolated, deferred, front-loaded <b>closure acquisition</b> for the standing EB follow — the
 * 2026-07-17 closure-loss RCA fix (see
 * {@code lode/reports/2026-07-18-upstream-leios-closure-error-kill.md}).
 *
 * <p><b>Why this exists.</b> The w27+ upstream offers an EB ({@code BlockOffer}) <em>before</em>
 * its own tx closure has completed ({@code missingEbTxs}, upstream {@code LeiosDemoLogic.hs:431}).
 * A {@code MsgLeiosBlockTxsRequest} naming any tx the upstream DB lacks hits Haskell {@code error
 * "Missing txBytes for offset …"} ({@code LeiosDemoLogic.hs:182}) — the exception kills the whole
 * connection (TCP reset), destroying the standing LeiosNotify stream riding the same link; after
 * reconnect the failed EB is never re-offered, so its closure is permanently lost (audited live:
 * 89 resets : 89 closure failures, 1:1 — ~75% of announced closures lost; bean voted on ~31% of
 * EBs). The fix, owner-approved:
 *
 * <ol>
 *   <li><b>Defer-then-pull.</b> After a bare {@code BlockOffer}, wait {@link #DEFER_MILLIS} for
 *       the peer's {@code BlockTxsOffer} — its completeness signal. An offer implies the peer
 *       HOLDS the closure, so an on-offer pull on the standing link cannot hit the error; when
 *       the offer arrives in time, no throwaway connection is dialed at all.
 *   <li><b>Throwaway connections.</b> A proactive pull for a never-offered closure runs on its
 *       own short-lived connection to the same upstream, so an upstream error-kill costs one
 *       throwaway socket — never the standing notify stream.
 *   <li><b>Front-loaded retry ladder.</b> Rung offsets are shaped by the vote window (upstream
 *       {@code LeiosVoting.hs:84-91,170}: {@code lHdrWaitSlots=3}, {@code lVoteWindowSlots=4},
 *       TooLate iff {@code now > announce+7}; Musashi slots are 1 s): the early rungs can still
 *       make the vote window, the late rungs salvage certify-at-child-slot + fold + serve. The
 *       ladder is bounded — a dead upstream never wedges anything and is never redialed
 *       unboundedly.
 * </ol>
 */
public final class LeiosClosurePuller implements AutoCloseable {

  /**
   * Pulls the closure of {@code point} over a <b>fresh throwaway connection</b> (dial, handshake,
   * fetch, close). Returns {@code true} iff the closure is held in the store afterwards; must
   * never throw (an upstream error-kill is an expected outcome).
   */
  @FunctionalInterface
  public interface Dialer {
    boolean pull(DemoPoint point, long replyTimeoutNanos);
  }

  /**
   * How long a bare BlockOffer waits for the peer's BlockTxsOffer before the throwaway ladder
   * engages. The budget: the offer arrives ≈ the announce slot {@code aw}; the vote window is
   * {@code [aw+3, aw+7]} (1 s slots), so a 2 s defer still leaves the first three ladder rungs
   * (+0/+1/+2 s ⇒ dials at ≈ aw+2/aw+3/aw+4) inside the window with ≥1.5 s margin each.
   */
  // CLAUDE: tune
  static final long DEFER_MILLIS = 2_000;

  /**
   * Ladder rung offsets (ms from ladder start, i.e. from defer expiry). Front-loaded: the first
   * three can still make the vote window (see {@link #DEFER_MILLIS}); +5 s is marginal
   * (≈ aw+7, the deadline slot itself); +15/+30 s salvage certify-at-child (the cert gap is
   * &gt;10 slots) + fold + serve. After the last rung the puller gives up — never unbounded.
   */
  static final long[] RUNG_OFFSETS_MILLIS = {0, 1_000, 2_000, 5_000, 15_000, 30_000};

  /** Rungs starting before this offset use the tight in-window per-reply bound. */
  static final long IN_WINDOW_HORIZON_MILLIS = 3_000;

  /** Per-reply bound for in-window rungs — keeps a hung dial from eating the next rung's slot. */
  static final long IN_WINDOW_REPLY_TIMEOUT_NANOS = 1_500_000_000L;

  /** Per-reply bound for salvage rungs (matches the WP9 targeted-fetch deadline). */
  static final long SALVAGE_REPLY_TIMEOUT_NANOS = 10_000_000_000L;

  /** At most this many throwaway pulls in flight at once (a burst of announcements is bounded). */
  static final int MAX_CONCURRENT_PULLS = 3;

  private final Dialer dialer;
  private final LeiosRelayStore store;
  private final BooleanSupplier running;
  private final long deferMillis;
  private final long[] rungOffsetsMillis;
  private final int maxConcurrent;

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
    this.dialer = dialer;
    this.store = store;
    this.running = running;
    this.deferMillis = deferMillis;
    this.rungOffsetsMillis = rungOffsetsMillis.clone();
    this.maxConcurrent = maxConcurrent;
  }

  /**
   * A hash-verified EB body just landed from a bare {@code BlockOffer} whose closure the store
   * does not hold: start defer-then-pull for it (idempotent per point).
   */
  public void ebOffered(DemoPoint point) {
    // not yet implemented — red
  }

  /**
   * The peer sent {@code BlockTxsOffer} for {@code point}: the standing link pulls it (safe —
   * the offer implies the closure is held upstream), so a pending deferred ladder stands down.
   */
  public void closureOffered(DemoPoint point) {
    // not yet implemented — red
  }

  /**
   * A standing-link on-offer pull finished WITHOUT completing the closure: engage the throwaway
   * ladder immediately (no defer — the offer signal was already consumed).
   */
  public void escalate(DemoPoint point) {
    // not yet implemented — red
  }

  /** Points with a live defer/ladder (observability + tests). */
  public int pendingCount() {
    return 0;
  }

  @Override
  public void close() {
    // not yet implemented — red
  }
}
