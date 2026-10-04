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
import java.util.function.Function;

/**
 * The per-entity rollout mode (interface freeze S0, {@code
 * lode/plan/2026-10-04-mithril-full-signer-implementation.md} §4 I6): whether bean signs, only
 * shadow-compares, or does nothing for each {@link SignedEntityKind}. Read from the system property
 * {@code cardano.bean.mithril.<entity>.mode} (values {@code off}/{@code shadow}/{@code sign}, case
 * insensitive), one property per entity, so each can be rolled out and rolled back independently
 * (plan §2 decision 4 "rollout gates", §7.7 "Rollout").
 *
 * <p>Defaults preserve today's behaviour exactly: {@link Mode#SIGN} for {@code
 * MithrilStakeDistribution} (bean already signs it in production) and {@link Mode#OFF} for the
 * three new entities (plan §4 I6; nothing new is wired into the signer loop by this interface
 * freeze regardless of what a flag says — S2 is where a non-OFF mode first has any effect).
 *
 * <p>Pure and testable like {@link com.zw3rk.bean.node.EnforcementPosture}'s resolvers: {@link
 * #resolve(Function)} takes a property lookup function rather than reading {@link
 * System#getProperty} directly, so a test drives it from a plain {@code Map} without touching real
 * system properties; {@link #fromSystemProperties()} is the production convenience that wires it to
 * the real ones.
 *
 * <p><b>REVIEW round-4 — {@code msd}'s {@link Mode#OFF} is parsed but not yet given meaning.</b>
 * {@link #resolveOne} treats every entity identically, so {@code cardano.bean.mithril.msd.mode=off}
 * parses to {@link Mode#OFF} exactly like any other entity's — but no {@link
 * MithrilSignerLoop.TickOutcome} value exists for "MSD disabled" (that enum's own S0 block
 * documents why: plan §4 I1 scopes new {@code *_DISABLED} values to the three new entities), and
 * nothing in this interface freeze consumes {@code msd}'s mode at all yet regardless of its value.
 * Before S2 wires this flag into the loop, the owner must decide whether MSD ever honours {@code
 * OFF} (needing a new, scope-exceeding {@code TickOutcome} ordinal) or never does (operator intent
 * logged and ignored, consistent with plan §2 decision 5, "MSD and forging are never affected") —
 * this freeze changes nothing either way.
 */
public record MithrilEntityFlags(Mode msd, Mode csd, Mode cdb, Mode ctx) {

  private static final System.Logger LOG = System.getLogger(MithrilEntityFlags.class.getName());

  /** One entity's rollout posture. */
  public enum Mode {
    /** Never compute or sign this entity. */
    OFF,
    /**
     * Compute the message and compare against sealed certificates, but never submit a signature.
     */
    SHADOW,
    /** Compute, sign, and submit — today's behaviour for MithrilStakeDistribution. */
    SIGN
  }

  /** The system-property prefix every entity's mode flag shares. */
  public static final String PROPERTY_PREFIX = "cardano.bean.mithril.";

  /** The system-property suffix every entity's mode flag shares. */
  public static final String PROPERTY_SUFFIX = ".mode";

  /**
   * The exact system-property name for {@code kind}'s mode flag, e.g. {@code
   * cardano.bean.mithril.ctx.mode} for {@link SignedEntityKind#CARDANO_TRANSACTIONS}.
   */
  public static String propertyName(SignedEntityKind kind) {
    return PROPERTY_PREFIX + entitySegment(kind) + PROPERTY_SUFFIX;
  }

  private static String entitySegment(SignedEntityKind kind) {
    return switch (kind) {
      case MITHRIL_STAKE_DISTRIBUTION -> "msd";
      case CARDANO_STAKE_DISTRIBUTION -> "csd";
      case CARDANO_DATABASE -> "cdb";
      case CARDANO_TRANSACTIONS -> "ctx";
    };
  }

  /** The shipped default for {@code kind} when its property is unset. */
  public static Mode defaultMode(SignedEntityKind kind) {
    return kind == SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION ? Mode.SIGN : Mode.OFF;
  }

  /**
   * Parse one property's raw value. Case-insensitive; {@code null} (property unset) <b>or any other
   * unrecognised value</b> yields {@code fallback} (REVIEW: a frozen rollout flag for one entity
   * must never be able to throw out of {@link #resolve}, since that is reached from {@code
   * MithrilSignerService.startIfEnabled}'s wiring and a typo there must not silently disable or
   * abort MSD — plan §2.5 "MSD and forging are never affected"). This method itself is silent about
   * which case applied; {@link #resolve} is the production entry point and logs an unrecognised
   * (non-null) value at {@code ERROR} — call this method directly only when that diagnostic is not
   * needed (e.g. a hermetic test of the parsing rule alone).
   */
  public static Mode parse(String raw, Mode fallback) {
    if (raw == null) {
      return fallback;
    }
    return switch (raw.trim().toUpperCase(java.util.Locale.ROOT)) {
      case "OFF" -> Mode.OFF;
      case "SHADOW" -> Mode.SHADOW;
      case "SIGN" -> Mode.SIGN;
      default -> fallback;
    };
  }

  /** Whether {@code raw} (already known non-null) is one of the three recognised mode names. */
  private static boolean isRecognised(String raw) {
    return switch (raw.trim().toUpperCase(java.util.Locale.ROOT)) {
      case "OFF", "SHADOW", "SIGN" -> true;
      default -> false;
    };
  }

  /** This flag set's mode for {@code kind}. */
  public Mode mode(SignedEntityKind kind) {
    return switch (kind) {
      case MITHRIL_STAKE_DISTRIBUTION -> msd;
      case CARDANO_STAKE_DISTRIBUTION -> csd;
      case CARDANO_DATABASE -> cdb;
      case CARDANO_TRANSACTIONS -> ctx;
    };
  }

  /**
   * Resolve all four entities' modes from {@code propertyLookup} (e.g. {@code System::getProperty},
   * or a test {@code Map}'s {@code get} for a hermetic test). Each entity's property is looked up
   * and parsed <b>independently</b> with {@link #defaultMode} as its fallback: one entity's
   * unrecognised value is logged at {@code ERROR} and replaced by that entity's own default — it
   * never changes another entity's mode and never throws (REVIEW; plan §2.5 isolation rule), so a
   * typo in, say, {@code cardano.bean.mithril.ctx.mode} can never disable or abort MSD signing.
   */
  public static MithrilEntityFlags resolve(Function<String, String> propertyLookup) {
    return new MithrilEntityFlags(
        resolveOne(propertyLookup, SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION),
        resolveOne(propertyLookup, SignedEntityKind.CARDANO_STAKE_DISTRIBUTION),
        resolveOne(propertyLookup, SignedEntityKind.CARDANO_DATABASE),
        resolveOne(propertyLookup, SignedEntityKind.CARDANO_TRANSACTIONS));
  }

  private static Mode resolveOne(Function<String, String> propertyLookup, SignedEntityKind kind) {
    String property = propertyName(kind);
    String raw = propertyLookup.apply(property);
    Mode fallback = defaultMode(kind);
    if (raw != null && !isRecognised(raw)) {
      LOG.log(
          Level.ERROR,
          "mithril: unrecognised value '"
              + raw
              + "' for "
              + property
              + " (expected off/shadow/sign) — using this entity's default ("
              + fallback
              + "); every other entity's flag is unaffected");
    }
    return parse(raw, fallback);
  }

  /** {@link #resolve} against the real JVM system properties — the production entry point. */
  public static MithrilEntityFlags fromSystemProperties() {
    return resolve(System::getProperty);
  }
}
