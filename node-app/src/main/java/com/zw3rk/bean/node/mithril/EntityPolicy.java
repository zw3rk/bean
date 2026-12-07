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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.System.Logger.Level;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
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
 * <p><b>Persistence.</b> The disabled flags, their origin and reason, and the consecutive-500 and
 * clean-match counters are persisted in a small snapshot under {@code <db>/mithril/policy} (see
 * "Persistence" below), so a restart does <em>not</em> lift a disable: an automatic, manual or
 * fault disable is sticky. The operator clears it with the one-shot boot property {@code
 * cardano.bean.mithril.<entity>.reenable=true} ({@link #reenableAtBoot}); a manual or fault disable
 * is never lifted by clean shadow matches. The per-attempt backoff window is deliberately not
 * persisted.
 */
public final class EntityPolicy {

  private static final System.Logger LOG = System.getLogger(EntityPolicy.class.getName());

  /** Longer than the longest backoff step (900 s): an older attempt time is never needed. */
  private static final java.time.Duration LAST_ATTEMPT_RETENTION = java.time.Duration.ofHours(1);

  /** REVIEW M8: "≤3 attempts with backoff per (type, beacon), then stop for that beacon". */
  public static final int MAX_ATTEMPTS_PER_BEACON = FileBeaconLedger.MAX_ATTEMPTS_BEFORE_EXHAUSTED;

  /**
   * REVIEW M8: "disable after two consecutive 500s on the same entity". Plan §8 item 7 / REVIEW
   * round-4 (Medium): <b>exactly</b> HTTP 500, not any 5xx — 502/503/504 are counted for metrics
   * only ({@link MithrilMetrics}'s {@code SERVER_ERROR_5XX} bucket), never for this policy
   * decision. M8's own rationale is specific: 500 is the aggregator's own rejection of an invalid
   * signature (upstream {@code signatures_routes.rs:134-137 @ 3f6cb73f}, {@code Some(_) | None =>}
   * at line 134, {@code Ok(reply::server_error(err))} at line 136) — "the only live negative
   * signal" — while 502/503/504 come from the edge/proxy during an outage and carry no information
   * about the message itself. Narrowing to exactly 500 means a transient infrastructure blip (a run
   * of 502/503/504s) can never auto-disable an entity for the ~3 epochs (~15 days) {@link
   * #DEFAULT_CLEAN_MATCHES_TO_REENABLE} would otherwise cost to recover from.
   */
  public static final int CONSECUTIVE_500_DISABLE_THRESHOLD = 2;

  /**
   * MW1's own judgment call (REVIEW names no concrete {@code N}; see the class javadoc): how many
   * consecutive clean shadow matches auto-lift a disablement.
   */
  public static final int DEFAULT_CLEAN_MATCHES_TO_REENABLE = 3;

  /** Seconds to wait before the next attempt at a beacon of {@code kind}. */
  @FunctionalInterface
  private interface Backoff {
    int seconds(SignedEntityKind kind, int attemptsSoFar);
  }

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
  private final Backoff backoff;
  private final int cleanMatchesToReenable;
  private final Map<SignedEntityKind, EntityState> entities = new EnumMap<>(SignedEntityKind.class);
  private final ConcurrentHashMap<String, Instant> lastAttemptAt = new ConcurrentHashMap<>();

  /** {@code null} for an in-memory-only policy (no persistence); see the "Persistence" section. */
  private final Path policyDir;

  private final Object persistLock = new Object();

  /** Production entry point, no persistence: see {@link #EntityPolicy(BeaconLedger, Path)}. */
  public EntityPolicy(BeaconLedger ledger) {
    this(
        ledger,
        Clock.systemUTC(),
        EntityPolicy::backoffSeconds,
        DEFAULT_CLEAN_MATCHES_TO_REENABLE,
        null);
  }

  /**
   * Production entry point with persistence (plan §8 item 7: "the policy state ... is persisted
   * beside the ledger under {@code <db>/mithril}"): real clock, the default doubling backoff, the
   * default re-enable N, state loaded from and saved under {@code policyDir} — a sibling of {@link
   * FileBeaconLedger}'s own {@code ledger} directory, e.g. {@code <db>/mithril/policy}.
   */
  public EntityPolicy(BeaconLedger ledger, Path policyDir) {
    this(
        ledger,
        Clock.systemUTC(),
        EntityPolicy::backoffSeconds,
        DEFAULT_CLEAN_MATCHES_TO_REENABLE,
        Objects.requireNonNull(policyDir, "policyDir"));
  }

  /** Package-visible: an injected clock, the per-kind default schedule, no persistence. */
  EntityPolicy(BeaconLedger ledger, Clock clock) {
    this(ledger, clock, EntityPolicy::backoffSeconds, DEFAULT_CLEAN_MATCHES_TO_REENABLE, null);
  }

  int trackedAttemptCount() {
    return lastAttemptAt.size();
  }

  /** Package-visible so tests can inject a fixed clock and backoff function, no persistence. */
  EntityPolicy(
      BeaconLedger ledger,
      Clock clock,
      IntUnaryOperator backoffSecondsByAttempt,
      int cleanMatchesToReenable) {
    this(ledger, clock, backoffSecondsByAttempt, cleanMatchesToReenable, null);
  }

  /** Package-visible: one schedule for every kind (tests), with persistence if given. */
  EntityPolicy(
      BeaconLedger ledger,
      Clock clock,
      IntUnaryOperator backoffSecondsByAttempt,
      int cleanMatchesToReenable,
      Path policyDir) {
    this(
        ledger,
        clock,
        (Backoff)
            ((kind, attemptsSoFar) ->
                Objects.requireNonNull(backoffSecondsByAttempt, "backoffSecondsByAttempt")
                    .applyAsInt(attemptsSoFar)),
        cleanMatchesToReenable,
        policyDir);
  }

  private EntityPolicy(
      BeaconLedger ledger,
      Clock clock,
      Backoff backoff,
      int cleanMatchesToReenable,
      Path policyDir) {
    this.ledger = Objects.requireNonNull(ledger, "ledger");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.backoff = Objects.requireNonNull(backoff, "backoff");
    if (cleanMatchesToReenable < 1) {
      throw new IllegalArgumentException(
          "cleanMatchesToReenable must be >= 1, got " + cleanMatchesToReenable);
    }
    this.cleanMatchesToReenable = cleanMatchesToReenable;
    this.policyDir = policyDir;
    for (SignedEntityKind kind : SignedEntityKind.values()) {
      entities.put(kind, new EntityState());
    }
    if (policyDir != null) {
      loadPersistedState();
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Persistence (plan §8 item 7: "the policy state (disabled flags, consecutive counts) is
  // persisted beside the ledger under <db>/mithril").
  //
  // Unlike FileBeaconLedger's growing append-only log, this state is a handful of fixed records
  // (one per SignedEntityKind) that change rarely, so it is kept as a single small FULL SNAPSHOT,
  // rewritten via a temp file + atomic move on every mutation (the same durable-rename technique
  // FileBeaconLedger's own truncateTornTail uses, REVIEW round-4) rather than an append log: at
  // every instant a reader sees either the complete old snapshot or the complete new one, never a
  // partial write, with no torn-tail recovery logic needed at all. lastAttemptAt (the backoff
  // window) is deliberately NOT part of this snapshot -- plan §8 item 7 scopes persistence to
  // "disabled flags, consecutive counts"; the backoff window stays process-lifetime-only exactly as
  // documented in the class javadoc (a restart never deadlocks a beacon waiting out a backoff it
  // can no longer remember starting).
  // ---------------------------------------------------------------------------------------------

  private static final String STATE_FILE_NAME = "state.log";
  private static final String STATE_FIELD_SEPARATOR = " ";

  /**
   * Rewrite {@link #policyDir}'s state file with every entity's current state (one line per {@link
   * SignedEntityKind}, enum order): {@code <wire tag> <disabled> <origin|NONE> <consecutive500>
   * <cleanShadowMatches> <base64(reason)>}. A no-op when {@link #policyDir} is {@code null}
   * (in-memory-only mode). Called after every state-mutating method ({@link
   * #disableInternal}/{@link #enable}/{@link #onHttpStatus}/{@link #onShadowResult}).
   */
  private void persistState() {
    if (policyDir == null) {
      return;
    }
    synchronized (persistLock) {
      StringBuilder sb = new StringBuilder();
      for (SignedEntityKind kind : SignedEntityKind.values()) {
        EntityState state = entities.get(kind);
        sb.append(kind.wireTag())
            .append(STATE_FIELD_SEPARATOR)
            .append(state.disabled)
            .append(STATE_FIELD_SEPARATOR)
            .append(state.disableOrigin == null ? "NONE" : state.disableOrigin.name())
            .append(STATE_FIELD_SEPARATOR)
            .append(state.consecutive500.get())
            .append(STATE_FIELD_SEPARATOR)
            .append(state.cleanShadowMatches.get())
            .append(STATE_FIELD_SEPARATOR)
            .append(
                Base64.getEncoder()
                    .encodeToString(state.disabledReason.getBytes(StandardCharsets.UTF_8)))
            .append(System.lineSeparator());
      }
      try {
        Files.createDirectories(policyDir);
        Path tmp = policyDir.resolve(STATE_FILE_NAME + ".tmp");
        Files.writeString(
            tmp,
            sb,
            StandardCharsets.UTF_8,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE,
            StandardOpenOption.DSYNC);
        Files.move(
            tmp,
            policyDir.resolve(STATE_FILE_NAME),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING);
        TxRangeRootStoreFile.fsyncDirectory(policyDir.toAbsolutePath());
      } catch (IOException e) {
        throw new UncheckedIOException(
            "failed to persist Mithril entity policy state under " + policyDir, e);
      }
    }
  }

  /**
   * Load {@link #policyDir}'s state file into {@link #entities}, if it exists. Missing is normal
   * (first boot) and leaves every entity at its freshly-constructed default (enabled, zero
   * counters). A row that does not parse, or a file that is not valid UTF-8, is corruption, not an
   * in-flight write (this file is only ever replaced via a whole-file atomic move, never appended
   * to or truncated in place — see {@link #persistState}). The file is then moved aside to {@code
   * state.log.corrupt-<ts>} at WARNING and nothing from it is applied; every non-MSD kind then
   * starts disabled (MANUAL) until the operator re-enables it. A bad file under {@code
   * <db>/mithril} never stops the node booting (plan section 2 decision 5). The loader does not
   * check how many rows the file has; a missing kind keeps its default.
   *
   * <p><b>Defence in depth for MSD.</b> {@link #disableInternal} already refuses to ever disable
   * {@link SignedEntityKind#MITHRIL_STAKE_DISTRIBUTION} on the <em>write</em> path; this guards the
   * <em>read</em> path too (a hand-edited or bit-flipped file) by simply never applying a disabled
   * row for MSD, logging a warning instead of trusting it.
   */
  private void loadPersistedState() {
    Path stateFile = policyDir.resolve(STATE_FILE_NAME);
    if (!Files.exists(stateFile)) {
      return;
    }
    Map<SignedEntityKind, PersistedRow> parsed = new EnumMap<>(SignedEntityKind.class);
    try {
      for (String line : Files.readAllLines(stateFile, StandardCharsets.UTF_8)) {
        if (!line.isBlank()) {
          PersistedRow row = parseRow(line);
          parsed.put(row.kind(), row);
        }
      }
    } catch (CharacterCodingException | RuntimeException e) {
      quarantineStateFile(stateFile, e);
      disableEveryKindAfterQuarantine();
      return;
    } catch (IOException e) {
      throw new UncheckedIOException(
          "failed to read the Mithril entity policy state at " + stateFile, e);
    }
    for (PersistedRow row : parsed.values()) {
      if (row.disabled() && row.kind() == SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION) {
        LOG.log(
            Level.WARNING,
            "mithril: ignoring a persisted disabled=true row for MithrilStakeDistribution at "
                + stateFile
                + " -- MSD is never disabled (plan section 2 decision 5)");
        continue;
      }
      EntityState state = entities.get(row.kind());
      state.disabled = row.disabled();
      state.disableOrigin = row.origin();
      state.disabledReason = row.reason();
      state.consecutive500.set(row.consecutive500());
      state.cleanShadowMatches.set(row.cleanShadowMatches());
    }
  }

  private record PersistedRow(
      SignedEntityKind kind,
      boolean disabled,
      DisableOrigin origin,
      int consecutive500,
      int cleanShadowMatches,
      String reason) {}

  /** AD57: only exactly {@code true}/{@code false}; a corrupted token must quarantine, not enable. */
  private static boolean parseStrictBoolean(String token, String line) {
    if (token.equals("true")) {
      return true;
    }
    if (token.equals("false")) {
      return false;
    }
    throw new IllegalStateException("bad disabled flag '" + token + "': " + line);
  }

  private static PersistedRow parseRow(String line) {
    String[] fields = line.split(STATE_FIELD_SEPARATOR, 6);
    if (fields.length != 6) {
      throw new IllegalStateException("expected 6 fields, got " + fields.length + ": " + line);
    }
    SignedEntityKind kind =
        SignedEntityKind.fromWireTag(fields[0])
            .orElseThrow(
                () -> new IllegalStateException("unknown entity kind " + fields[0] + ": " + line));
    return new PersistedRow(
        kind,
        parseStrictBoolean(fields[1], line),
        fields[2].equals("NONE") ? null : DisableOrigin.valueOf(fields[2]),
        Integer.parseInt(fields[3]),
        Integer.parseInt(fields[4]),
        new String(Base64.getDecoder().decode(fields[5]), StandardCharsets.UTF_8));
  }

  /**
   * A corrupt file may have held a MANUAL or fault disable that is now unknown. Fail closed: every
   * kind that can be disabled starts disabled (MANUAL origin, so clean shadow matches never lift
   * it) until the operator sets {@code cardano.bean.mithril.<entity>.reenable=true} (S2e). MSD is
   * exempt ({@link #disableInternal}).
   */
  private void disableEveryKindAfterQuarantine() {
    for (SignedEntityKind kind : SignedEntityKind.values()) {
      applyDisable(
          kind,
          "policy state.log was corrupt and quarantined: disable flags unknown, kept off until the"
              + " operator re-enables",
          DisableOrigin.MANUAL);
    }
    persistState();
  }

  private void quarantineStateFile(Path stateFile, Exception cause) {
    try {
      CorruptFiles.quarantine(LOG, stateFile, cause);
    } catch (IOException e) {
      throw new UncheckedIOException(
          "the Mithril entity policy state at " + stateFile + " is corrupt and cannot be moved", e);
    }
  }

  /**
   * Seconds to wait before attempt {@code attemptsSoFar + 1} at a beacon of {@code kind} (plan
   * section 9 ruling): 3 attempts per beacon for every kind; CTx 5/10/20 s, CDB 10/20/40 s, CSD and
   * MSD 60/300/900 s. For scale, upstream's open-message timeouts @ 3f6cb73f are CTx 600 s, CDB 600
   * s, CSD 1800 s, MSD 3600 s ({@code mithril-common/src/entities/signed_entity_type.rs:146-154},
   * {@code get_open_message_timeout}); the observed open-to-seal time of a CTx beacon is 48-114 s.
   * Only a real submission attempt is ever recorded as an attempt, so a not-ready tick never burns
   * this budget. A count past the table repeats the last step.
   */
  static int backoffSeconds(SignedEntityKind kind, int attemptsSoFar) {
    int[] steps =
        switch (kind) {
          case CARDANO_TRANSACTIONS -> new int[] {5, 10, 20};
          case CARDANO_DATABASE -> new int[] {10, 20, 40};
          case CARDANO_STAKE_DISTRIBUTION, MITHRIL_STAKE_DISTRIBUTION -> new int[] {60, 300, 900};
        };
    return steps[Math.min(Math.max(attemptsSoFar, 1), steps.length) - 1];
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
        Instant eligibleAt = last.plusSeconds(backoff.seconds(kind, attemptsSoFar));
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
    Instant now = clock.instant();
    // A timestamp older than the longest backoff can no longer delay anything: admit() treats a
    // missing one as "backoff elapsed". Dropping them keeps this map to the beacons in flight.
    Instant horizon = now.minus(LAST_ATTEMPT_RETENTION);
    lastAttemptAt.values().removeIf(t -> t.isBefore(horizon));
    lastAttemptAt.put(beaconStateKey(beacon.kind(), BeaconLedger.beaconKey(beacon)), now);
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
    } else if ((statusCode < 500 || statusCode >= 600)
        && statusCode != 408
        && statusCode != 425
        && statusCode != 429) {
      // A non-5xx (success, or a 4xx client-side terminal) is real evidence the entity is working
      // again -- reset. A 502/503/504 or a transient 408/425/429, by contrast, is left alone:
      // neither evidence of success (so it must not reset) nor evidence of a bad signature (so it
      // must not count either) -- see the class-level rationale above.
      state.consecutive500.set(0);
    }
    // Persist unconditionally: the consecutive500 count itself is part of plan §8 item 7's
    // "consecutive counts" and must survive a restart even on a tick that does NOT cross the
    // disable threshold (a threshold-crossing call also persists again via autoDisable,
    // harmlessly).
    persistState();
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
    // Persist unconditionally, same reasoning as onHttpStatus: cleanShadowMatches must survive a
    // restart even on a tick that does not cross the re-enable threshold (a threshold-crossing call
    // also persists again via enable()/autoDisable(), harmlessly).
    persistState();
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
   * <p><b>Plan §8 item 7 / REVIEW round-5 (Blocking) — a {@link DisableOrigin#MANUAL} disable is
   * never downgraded to {@link DisableOrigin#AUTOMATIC}.</b> Before this fix, this method
   * unconditionally overwrote {@link EntityState#disableOrigin} with the CURRENT call's {@code
   * origin}: an operator's {@link #disable} (origin {@code MANUAL}) left the entity disabled while
   * the shadow comparator — or {@link #onHttpStatus}'s two-consecutive-500 rule — kept running
   * against it; the very next {@link #autoDisable} call (one shadow MISMATCH, or two more
   * consecutive 500s) then silently rewrote {@code disableOrigin} to {@code AUTOMATIC}, after which
   * {@code N} clean shadow matches auto-re-enabled an entity the operator had deliberately taken
   * offline — exactly what plan §8 item 7 ("a MANUAL disable is lifted only manually") forbids. The
   * fix: once an entity is disabled with origin {@code MANUAL}, a later {@link #autoDisable} call
   * still records the new {@code reason} and still resets {@link EntityState#cleanShadowMatches}
   * (the signal genuinely happened and must still demand fresh matches once the entity IS manually
   * re-enabled), but leaves {@code disableOrigin} as {@code MANUAL}. A later {@link #disable} call
   * (itself always origin {@code MANUAL}) is unaffected by this guard either way.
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
    applyDisable(kind, reason, origin);
    persistState();
  }

  /**
   * {@link #disableInternal} without the persist, so a caller disabling many kinds persists once.
   */
  private void applyDisable(SignedEntityKind kind, String reason, DisableOrigin origin) {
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
    boolean keepExistingManualOrigin =
        state.disabled && state.disableOrigin == DisableOrigin.MANUAL;
    state.disabled = true;
    if (!keepExistingManualOrigin) {
      state.disableOrigin = origin;
    }
    state.disabledReason = reason;
    state.cleanShadowMatches.set(0);
    if (wasEnabled) {
      LOG.log(
          Level.WARNING, "mithril: disabling " + kind.wireTag() + " (" + origin + "): " + reason);
    }
  }

  /**
   * The operator's one-shot boot re-enable ({@code cardano.bean.mithril.<entity>.reenable=true}):
   * clears {@code kind}'s persisted disable whatever its origin (a MANUAL or fault disable that
   * clean shadow matches never lift included) and resets its counters. Returns the previous origin
   * and reason when {@code kind} was disabled, empty when there was nothing to clear. Never applies
   * to MSD, which cannot be disabled.
   */
  Optional<String> reenableAtBoot(SignedEntityKind kind) {
    EntityState state = entities.get(kind);
    if (!state.disabled) {
      return Optional.empty();
    }
    String previous = "was disabled (" + state.disableOrigin + "): " + state.disabledReason;
    enable(kind, "operator re-enable at boot");
    return Optional.of(previous);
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
    persistState();
  }
}
