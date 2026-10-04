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
package com.zw3rk.bean.node.mithril;

import java.lang.System.Logger.Level;
import java.time.Clock;
import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntUnaryOperator;

/**
 * The "wrong-message policy" state machine (REVIEW M8; plan {@code
 * lode/plan/2026-10-04-mithril-full-signer-implementation.md} §2 decision 5, §5 MW1 row): governs
 * whether a tick may attempt a given {@code (type, beacon)} at all, and auto-disables an entire
 * entity type on a strong enough negative signal.
 *
 * <h2>Two independent axes</h2>
 *
 * <ul>
 *   <li><b>Per-beacon admission</b> ({@link #admit}): at most {@link
 *       FileBeaconLedger#MAX_ATTEMPTS_BEFORE_EXHAUSTED} attempts per {@code (type, beacon)}, with
 *       backoff between them (REVIEW M8 "≤3 attempts with backoff per (type, beacon), then stop for
 *       that beacon"). Backed by {@link BeaconLedger#attempts}/{@link BeaconLedger#handled} for the
 *       durable count, and an in-memory last-attempt timestamp for the backoff window itself — the
 *       timestamp is deliberately <b>not</b> persisted (a restart never leaves a beacon stuck
 *       waiting out a backoff it can no longer remember starting; see {@link #admit}'s javadoc).
 *   <li><b>Per-entity circuit breaker</b> ({@link #isEnabled}/{@link #disable}/{@link #enable}):
 *       auto-disabled on a shadow {@link ShadowComparator.Verdict#MISMATCH} or two
 *       <b>consecutive</b> HTTP 5xx responses for the same entity (REVIEW: "let the shadow
 *       comparator — not the HTTP code — drive auto-disable; also disable after two consecutive
 *       500s on the same entity, since 500 is the only live negative signal"), lifted either
 *       manually ({@link #enable}) or automatically after {@code N} consecutive clean shadow
 *       matches (REVIEW: "re-enable manually or after N clean shadow matches"). {@code N} is {@link
 *       #DEFAULT_CLEAN_MATCHES_TO_REENABLE} by default — the review names no concrete value, so
 *       this is MW1's own judgment call, documented here and in the task report;
 *       constructor-injectable for an owner to tune.
 * </ul>
 *
 * <p><b>MSD can never be disabled by this class.</b> Nothing in {@link MithrilSignerLoop}, {@link
 * SignedEntityKind#MITHRIL_STAKE_DISTRIBUTION}'s path included, consults this policy by this freeze
 * (S2 wires it in) — plan §2 decision 5: "MSD and forging are never affected". A caller that
 * disables {@code CardanoDatabase} cannot, even by construction, reach {@code
 * MITHRIL_STAKE_DISTRIBUTION}'s independent per-entity state (each {@link SignedEntityKind} owns
 * its own counters and disabled flag — see {@code EntityPolicyTest
 * #disablingOneEntityNeverAffectsAnother}). <b>Round-3 (#2):</b> this is now also enforced directly
 * — {@link #disable} is a no-op for MSD regardless of caller, so even a stray call (manual or
 * automatic) cannot disable it; see {@code EntityPolicyTest#msdIsExemptFrom*}.
 *
 * <p><b>REVIEW round-2 — the disabled flag itself is in-memory only, unlike {@link BeaconLedger}'s
 * per-beacon state.</b> A process restart silently lifts any auto-disable this class ever applied,
 * shadow-{@code MISMATCH}-triggered or two-consecutive-5xx-triggered alike, even though the
 * condition that caused it (a builder computing the wrong message, or an aggregator returning 5xx)
 * may still hold. This freeze does not persist {@link EntityState#disabled}/{@link
 * EntityState#disabledReason} under {@code <db>/mithril} the way {@link FileBeaconLedger} persists
 * its own state, and does not choose to here either — MW1's gate (plan §5) is the per-beacon ledger
 * and the offline shadow match, neither of which exercises this flag's restart behaviour. Whoever
 * wires this policy into a live loop (S2, per the "MSD is never touched" paragraph above) must
 * treat that wiring as the point this is decided: either persist the flag beside the ledger (same
 * append-log technique, keyed on {@link SignedEntityKind} alone since there is one flag per kind,
 * not per beacon), or accept that every restart gives a previously-auto-disabled entity type a
 * fresh {@link #MAX_ATTEMPTS_PER_BEACON}-attempt budget on its next beacon before the same signal
 * (MISMATCH or 5xx) can disable it again.
 */
public final class EntityPolicy {

  private static final System.Logger LOG = System.getLogger(EntityPolicy.class.getName());

  /** REVIEW M8: "≤3 attempts with backoff per (type, beacon), then stop for that beacon". */
  public static final int MAX_ATTEMPTS_PER_BEACON = FileBeaconLedger.MAX_ATTEMPTS_BEFORE_EXHAUSTED;

  /**
   * REVIEW M8: "disable after two consecutive 500s on the same entity". Plan §8 item 7 / REVIEW
   * round-4 (Medium): <b>exactly</b> HTTP 500, not any 5xx — 502/503/504 are counted for metrics
   * only ({@link MithrilMetrics}'s {@code SERVER_ERROR_5XX} bucket), never for this policy
   * decision. M8's own rationale is specific: 500 is the aggregator's own rejection of an invalid
   * signature (upstream {@code signatures_routes.rs:136-139}, {@code Some(_) | None =>
   * reply::server_error}) — "the only live negative signal" — while 502/503/504 come from the
   * edge/proxy during an outage and carry no information about the message itself. Narrowing to
   * exactly 500 means a transient infrastructure blip (a run of 502/503/504s) can never
   * auto-disable an entity for the ~3 epochs (~15 days) {@link #DEFAULT_CLEAN_MATCHES_TO_REENABLE}
   * would otherwise cost to recover from.
   */
  public static final int CONSECUTIVE_500_DISABLE_THRESHOLD = 2;

  /**
   * MW1's own judgment call (REVIEW names no concrete {@code N}; see the class javadoc): how many
   * consecutive clean shadow matches auto-lift a disablement.
   */
  public static final int DEFAULT_CLEAN_MATCHES_TO_REENABLE = 3;

  /** What {@link #admit} decided for one {@code (type, beacon)} this call. */
  public enum Admission {
    /** The entity is enabled and this beacon has budget left — go ahead. */
    PROCEED,
    /** The entity itself is disabled (shadow MISMATCH, two consecutive 500s, or manual); skip. */
    ENTITY_DISABLED,
    /** This beacon already hit {@link #MAX_ATTEMPTS_PER_BEACON} or a terminal ledger outcome. */
    BEACON_EXHAUSTED,
    /** An attempt was already made for this beacon and its backoff window has not elapsed. */
    BACKOFF
  }

  /**
   * How an entity came to be disabled (plan §8 item 7: "N = 3 clean shadow matches re-enable an
   * AUTOMATIC disable; a MANUAL disable is lifted only manually"). {@code null} on an {@link
   * EntityState} that is currently enabled.
   */
  public enum DisableOrigin {
    /** Triggered by this class itself: two consecutive HTTP 500s, or a shadow MISMATCH. */
    AUTOMATIC,
    /** Triggered by a direct {@link #disable} call — an operator action, never automatic. */
    MANUAL
  }

  private static final class EntityState {
    volatile boolean disabled;
    volatile DisableOrigin disableOrigin;
    volatile String disabledReason = "";
    final AtomicInteger consecutive500 = new AtomicInteger();
    final AtomicInteger cleanShadowMatches = new AtomicInteger();
  }

  private final BeaconLedger ledger;
  private final Clock clock;
  private final IntUnaryOperator backoffSecondsByAttempt;
  private final int cleanMatchesToReenable;
  private final Map<SignedEntityKind, EntityState> entities = new EnumMap<>(SignedEntityKind.class);
  private final ConcurrentHashMap<String, Instant> lastAttemptAt = new ConcurrentHashMap<>();

  /** Production entry point: real clock, the default doubling backoff, the default re-enable N. */
  public EntityPolicy(BeaconLedger ledger) {
    this(
        ledger,
        Clock.systemUTC(),
        EntityPolicy::defaultBackoffSeconds,
        DEFAULT_CLEAN_MATCHES_TO_REENABLE);
  }

  /** Full constructor — package-visible so tests can inject a fixed clock and backoff function. */
  EntityPolicy(
      BeaconLedger ledger,
      Clock clock,
      IntUnaryOperator backoffSecondsByAttempt,
      int cleanMatchesToReenable) {
    this.ledger = Objects.requireNonNull(ledger, "ledger");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.backoffSecondsByAttempt =
        Objects.requireNonNull(backoffSecondsByAttempt, "backoffSecondsByAttempt");
    if (cleanMatchesToReenable < 1) {
      throw new IllegalArgumentException(
          "cleanMatchesToReenable must be >= 1, got " + cleanMatchesToReenable);
    }
    this.cleanMatchesToReenable = cleanMatchesToReenable;
    for (SignedEntityKind kind : SignedEntityKind.values()) {
      entities.put(kind, new EntityState());
    }
  }

  /**
   * The default backoff before attempt {@code attemptsSoFar + 1}: 30s, 60s, 120s — doubling per
   * attempt. {@link #MAX_ATTEMPTS_PER_BEACON} = 3 means the 3rd backoff (120s) is never actually
   * waited out in practice (the beacon is exhausted once attempt 3 is recorded), but the formula is
   * kept monotone and simple rather than special-cased, in case an owner raises the attempt cap.
   */
  static int defaultBackoffSeconds(int attemptsSoFar) {
    int exponent = Math.max(0, attemptsSoFar - 1);
    return 30 * (1 << Math.min(exponent, 6)); // capped shift so this can never overflow
  }

  /** Whether {@code kind} is currently allowed to attempt anything at all. */
  public boolean isEnabled(SignedEntityKind kind) {
    return !entities.get(kind).disabled;
  }

  /** Why {@code kind} is disabled, if it is. */
  public Optional<String> disabledReason(SignedEntityKind kind) {
    EntityState state = entities.get(kind);
    return state.disabled ? Optional.of(state.disabledReason) : Optional.empty();
  }

  /**
   * Whether {@code kind}'s current disablement (if any) is {@link DisableOrigin#AUTOMATIC} or
   * {@link DisableOrigin#MANUAL} (plan §8 item 7) — e.g. for an operator tool to show "will
   * auto-recover after N clean matches" only when that is actually true. Empty when {@code kind} is
   * enabled.
   */
  public Optional<DisableOrigin> disableOrigin(SignedEntityKind kind) {
    EntityState state = entities.get(kind);
    return state.disabled ? Optional.ofNullable(state.disableOrigin) : Optional.empty();
  }

  /**
   * Whether a tick may attempt {@code beacon} right now. Consults, in order: the entity-level
   * circuit breaker, the ledger's own terminal/exhausted-attempts state, then this policy's
   * in-memory backoff window. Never mutates anything — see {@link #recordAttemptStarted} and {@link
   * #onHttpStatus}/{@link #onShadowResult} for the calls that do.
   */
  public Admission admit(Beacon beacon) {
    SignedEntityKind kind = beacon.kind();
    if (!isEnabled(kind)) {
      return Admission.ENTITY_DISABLED;
    }
    String beaconKey = BeaconLedger.beaconKey(beacon);
    if (ledger.handled(kind, beaconKey)
        || ledger.attempts(kind, beaconKey) >= MAX_ATTEMPTS_PER_BEACON) {
      return Admission.BEACON_EXHAUSTED;
    }
    int attemptsSoFar = ledger.attempts(kind, beaconKey);
    if (attemptsSoFar > 0) {
      Instant last = lastAttemptAt.get(beaconStateKey(kind, beaconKey));
      if (last != null) {
        Instant eligibleAt = last.plusSeconds(backoffSecondsByAttempt.applyAsInt(attemptsSoFar));
        if (clock.instant().isBefore(eligibleAt)) {
          return Admission.BACKOFF;
        }
      }
    }
    return Admission.PROCEED;
  }

  /**
   * Mark that an attempt at {@code beacon} is starting now, for {@link #admit}'s backoff window.
   */
  public void recordAttemptStarted(Beacon beacon) {
    lastAttemptAt.put(
        beaconStateKey(beacon.kind(), BeaconLedger.beaconKey(beacon)), clock.instant());
  }

  private static String beaconStateKey(SignedEntityKind kind, String beaconKey) {
    return kind.wireTag() + "\u0000" + beaconKey;
  }

  /**
   * Report one HTTP response's status for {@code kind} (plan §5 MW1 "per-entity counters
   * 201/202/410/400/404/5xx"). Exactly 500 increments the consecutive-500 counter, auto-disabling
   * at {@link #CONSECUTIVE_500_DISABLE_THRESHOLD}; any other status resets that counter to 0 — only
   * <b>consecutive</b> 500s count (REVIEW).
   *
   * <p><b>Plan §8 item 7 / REVIEW round-4 (Medium) — 502/503/504 are deliberately inert here.</b>
   * They are neither counted toward the consecutive-500 disable threshold NOR treated as a "the
   * problem went away" reset: {@link #CONSECUTIVE_500_DISABLE_THRESHOLD}'s javadoc explains why
   * they carry no information about the message either way. {@link MithrilMetrics#recordResponse}
   * still buckets every 5xx (incl. these) into {@code SERVER_ERROR_5XX} for observability — that is
   * counting, not policy, and is this policy's caller's job, not this method's.
   */
  public void onHttpStatus(SignedEntityKind kind, int statusCode) {
    EntityState state = entities.get(kind);
    if (statusCode == 500) {
      int consecutive = state.consecutive500.incrementAndGet();
      if (consecutive >= CONSECUTIVE_500_DISABLE_THRESHOLD) {
        autoDisable(kind, "two consecutive HTTP 500 responses (REVIEW M8)");
      }
    } else if (statusCode < 500 || statusCode >= 600) {
      // A non-5xx (success, or a 4xx client-side terminal) is real evidence the entity is working
      // again -- reset. A 502/503/504, by contrast, is left alone: neither evidence of success (so
      // it must not reset) nor evidence of a bad signature (so it must not count either) -- see the
      // class-level rationale above.
      state.consecutive500.set(0);
    }
  }

  /**
   * Report one shadow comparison's verdict for {@code kind}. A {@link
   * ShadowComparator.Verdict#MISMATCH} disables the entity immediately (an {@link
   * DisableOrigin#AUTOMATIC} disable) and resets the clean-match counter; a {@link
   * ShadowComparator.Verdict#MATCH} increments it, auto-re-enabling a currently disabled entity
   * once it reaches the constructor's {@code cleanMatchesToReenable} (REVIEW: "N clean shadow
   * matches") — but <b>only</b> when that disable was itself {@link DisableOrigin#AUTOMATIC} (plan
   * §8 item 7: "a MANUAL disable is lifted only manually"); see {@link #disable}.
   */
  public void onShadowResult(SignedEntityKind kind, ShadowComparator.Verdict verdict) {
    EntityState state = entities.get(kind);
    if (verdict == ShadowComparator.Verdict.MISMATCH) {
      // autoDisable() itself resets cleanShadowMatches (see disableInternal's javadoc) -- no need
      // to do it here too.
      autoDisable(kind, "shadow MISMATCH (REVIEW M8)");
    } else {
      int clean = state.cleanShadowMatches.incrementAndGet();
      if (state.disabled
          && state.disableOrigin == DisableOrigin.AUTOMATIC
          && clean >= cleanMatchesToReenable) {
        enable(kind, clean + " consecutive clean shadow matches");
      }
    }
  }

  /**
   * Disable {@code kind} <b>manually</b> (an operator action) with {@code reason}. Plan §8 item 7:
   * a manual disable is lifted only by an explicit {@link #enable} call — never automatically by N
   * clean shadow matches, unlike {@link #autoDisable}. Internal triggers ({@link #onHttpStatus}'s
   * two-consecutive-500 rule, {@link #onShadowResult}'s MISMATCH) never call this method; they call
   * {@link #autoDisable}.
   */
  public void disable(SignedEntityKind kind, String reason) {
    disableInternal(kind, reason, DisableOrigin.MANUAL);
  }

  /**
   * Disable {@code kind} <b>automatically</b> (this class's own two-consecutive-500 rule or a
   * shadow MISMATCH) with {@code reason}. Unlike {@link #disable}, an {@link
   * DisableOrigin#AUTOMATIC} disable from here IS eligible for {@link #onShadowResult}'s N-clean-
   * match auto-lift.
   */
  private void autoDisable(SignedEntityKind kind, String reason) {
    disableInternal(kind, reason, DisableOrigin.AUTOMATIC);
  }

  /**
   * Shared disable logic for both {@link #disable} and {@link #autoDisable}, logged once per
   * transition.
   *
   * <p>Resets {@link EntityState#cleanShadowMatches} to 0 regardless of which path disabled the
   * entity (REVIEW round-2: a 500-triggered or manual disable must demand {@code N} <b>fresh</b>
   * matches afterward, the same as a MISMATCH-triggered one — otherwise matches banked before the
   * disable silently carry over and the entity can re-enable on the very next match).
   *
   * <p><b>REVIEW round-3 (#2) — {@link SignedEntityKind#MITHRIL_STAKE_DISTRIBUTION} is exempt,
   * unconditionally.</b> Plan §2 decision 5 ("MSD and forging are never affected") previously held
   * only by convention — nothing in this class stopped a stray {@link #onHttpStatus}, {@link
   * #onShadowResult} or a direct manual call from disabling MSD like any other kind, relying
   * entirely on {@code MithrilSignerLoop} never routing MSD through this policy. Guarding it here,
   * in the one method every disable path funnels through, makes the guarantee true in code instead
   * of by convention: MSD's {@link EntityState#disabled} can never become {@code true}, so {@link
   * #isEnabled} and {@link #admit} can never report it disabled, regardless of how disabling it was
   * attempted.
   */
  private void disableInternal(SignedEntityKind kind, String reason, DisableOrigin origin) {
    if (kind == SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION) {
      LOG.log(
          Level.DEBUG,
          "mithril: ignoring a disable request for "
              + kind.wireTag()
              + " ("
              + reason
              + ") -- MSD is never auto-disabled (plan section 2 decision 5)");
      return;
    }
    EntityState state = entities.get(kind);
    boolean wasEnabled = !state.disabled;
    state.disabled = true;
    state.disableOrigin = origin;
    state.disabledReason = reason;
    state.cleanShadowMatches.set(0);
    if (wasEnabled) {
      LOG.log(
          Level.WARNING, "mithril: disabling " + kind.wireTag() + " (" + origin + "): " + reason);
    }
  }

  /** Re-enable {@code kind} (manual operator action, or N clean matches) and reset its counters. */
  public void enable(SignedEntityKind kind, String reason) {
    EntityState state = entities.get(kind);
    boolean wasDisabled = state.disabled;
    state.disabled = false;
    state.disableOrigin = null;
    state.disabledReason = "";
    state.consecutive500.set(0);
    state.cleanShadowMatches.set(0);
    if (wasDisabled) {
      LOG.log(Level.INFO, "mithril: re-enabling " + kind.wireTag() + ": " + reason);
    }
  }
}
