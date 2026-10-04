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
 */
public record MithrilEntityFlags(Mode msd, Mode csd, Mode cdb, Mode ctx) {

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
   * Parse one property's raw value. Case-insensitive; {@code null} (property unset) yields {@code
   * fallback}. Any other unrecognised value throws {@link IllegalArgumentException} — fail fast at
   * startup rather than silently falling back on a typo'd flag (matches {@code
   * RetentionPolicy.parse}'s convention elsewhere in this codebase).
   */
  public static Mode parse(String raw, Mode fallback) {
    if (raw == null) {
      return fallback;
    }
    return switch (raw.trim().toUpperCase(java.util.Locale.ROOT)) {
      case "OFF" -> Mode.OFF;
      case "SHADOW" -> Mode.SHADOW;
      case "SIGN" -> Mode.SIGN;
      default ->
          throw new IllegalArgumentException(
              "unrecognised Mithril entity mode '" + raw + "' (expected off/shadow/sign)");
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
   * and parsed independently with {@link #defaultMode} as its fallback.
   */
  public static MithrilEntityFlags resolve(Function<String, String> propertyLookup) {
    return new MithrilEntityFlags(
        parse(
            propertyLookup.apply(propertyName(SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION)),
            defaultMode(SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION)),
        parse(
            propertyLookup.apply(propertyName(SignedEntityKind.CARDANO_STAKE_DISTRIBUTION)),
            defaultMode(SignedEntityKind.CARDANO_STAKE_DISTRIBUTION)),
        parse(
            propertyLookup.apply(propertyName(SignedEntityKind.CARDANO_DATABASE)),
            defaultMode(SignedEntityKind.CARDANO_DATABASE)),
        parse(
            propertyLookup.apply(propertyName(SignedEntityKind.CARDANO_TRANSACTIONS)),
            defaultMode(SignedEntityKind.CARDANO_TRANSACTIONS)));
  }

  /** {@link #resolve} against the real JVM system properties — the production entry point. */
  public static MithrilEntityFlags fromSystemProperties() {
    return resolve(System::getProperty);
  }
}
