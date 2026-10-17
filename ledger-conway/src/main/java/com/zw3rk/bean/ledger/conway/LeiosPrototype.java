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
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.cbor.PParamUpdateGrammar;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Which Ouroboros Leios generation this node speaks.
 *
 * <p>The kept generations are {@link #W36} (live Musashi) and {@link #W42}. {@link #NONE} is not a
 * generation: a mainnet, preview or preprod node without {@code --leios} answers it from {@link
 * #active()}, so {@code atLeast(W36)} and {@code atLeast(W42)} stay false. It is never a stand-in
 * for {@link #W36}.
 *
 * <p>A {@code --leios} boot reads the generation from the top-level key count of {@code
 * dijkstra-genesis.json}: {@value #W36_GENESIS_KEYS} keys is {@link #W36}, {@value
 * #W42_GENESIS_KEYS} keys is {@link #W42}, and any other count is refused. {@code
 * -Dcardano.bean.leios.prototype}, when set, may only assert that count. A contradiction refuses
 * boot. The property does not select a generation, and {@link #active()} does not read it.
 *
 * <p>{@link #W42} is detected and then refused by {@link #arm(LeiosPrototype)} until W42-10. The
 * former rc-2026w41 rules are not a complete w42 node, and arming them on a 24-key genesis would
 * fork a respin. {@code -Dcardano.bean.leios.w42.allowIncomplete=true} is the dev/test opt-in that
 * arms it early. W42-10 removes that gate. {@link #W36} bytes stay on the {@code !atLeast(W42)}
 * arm.
 *
 * <p>The constants are declared {@code NONE}, then {@code W36}, then {@code W42}. A rule a
 * generation introduced and its successors kept is tested with {@link #atLeast(LeiosPrototype)}.
 */
public enum LeiosPrototype {

  /**
   * No Leios generation. The answer {@link #active()} gives when the boot sequence has not armed
   * one. Ordered below every generation, so {@code NONE.atLeast(W36)} and {@code NONE.atLeast(W42)}
   * are false. Conway rules are the {@code !atLeast(W36)} arms, which this state takes.
   */
  NONE,

  /**
   * {@code prototype-2026w36}, the live Musashi generation. A dijkstra-genesis with {@value
   * #W36_GENESIS_KEYS} top-level keys declares it.
   */
  W36,

  /**
   * {@code rc-2026w42}. A dijkstra-genesis with {@value #W42_GENESIS_KEYS} top-level keys declares
   * it. Ordered after {@link #W36}, so {@code W36.atLeast(W42)} is false and {@code
   * W42.atLeast(W36)} holds.
   *
   * <p><b>Recognised, not yet supported.</b> {@link #arm(LeiosPrototype)} refuses it until W42-10,
   * so a 24-key boot stops and does not run the former rc-2026w41 rules. A dev or test process arms
   * it early with {@code -D}{@value #ALLOW_INCOMPLETE_W42}{@code =true}.
   */
  W42;

  /** Top-level keys in a W36 dijkstra-genesis (the live Musashi document). */
  public static final int W36_GENESIS_KEYS = 16;

  /**
   * Top-level keys in a W42 dijkstra-genesis (the W36 shape plus the eight rc-2026w41 parameters).
   */
  public static final int W42_GENESIS_KEYS = 24;

  /**
   * Whether this generation is {@code other} or a later one. {@code NONE.atLeast(W36)} and {@code
   * NONE.atLeast(W42)} do not hold. The comparison follows the declaration order.
   */
  public boolean atLeast(LeiosPrototype other) {
    return compareTo(java.util.Objects.requireNonNull(other, "other")) >= 0;
  }

  /**
   * Optional assertion. {@code w36} / {@code w42}; unset lets the genesis decide. {@code w35} and
   * {@code w41} are not generations of this build. Anything else throws. This property does not arm
   * {@link #W42}.
   */
  public static final String PROPERTY = "cardano.bean.leios.prototype";

  /**
   * Dev/test opt-in that lets {@link #arm(LeiosPrototype)} accept {@link #W42} before W42-10. Only
   * the value {@code true} arms it. Unset, {@code false}, and every other value refuse.
   */
  public static final String ALLOW_INCOMPLETE_W42 = "cardano.bean.leios.w42.allowIncomplete";

  /** The generation the boot sequence armed, or {@code null} while nothing has been armed. */
  private static final AtomicReference<LeiosPrototype> ARMED = new AtomicReference<>();

  /**
   * The generation this process speaks: the {@linkplain #arm(LeiosPrototype) armed} value, else
   * {@link #NONE}. A node without {@code --leios} does not arm, so readers see {@link #NONE}. This
   * method does not read {@link #PROPERTY}.
   */
  public static LeiosPrototype active() {
    LeiosPrototype armed = ARMED.get();
    return armed != null ? armed : NONE;
  }

  /**
   * Arm the generation for this process. Idempotent for the same value; a conflicting re-arm
   * throws. {@link #NONE} may be armed by a test. A {@code --leios} boot arms {@link #W36}
   * directly. {@link #W42} is refused until W42-10 unless {@link #ALLOW_INCOMPLETE_W42} is {@code
   * true}, and a refused call leaves the process unarmed.
   */
  public static void arm(LeiosPrototype prototype) {
    if (prototype == null) {
      throw new IllegalArgumentException("the Leios prototype generation must not be null");
    }
    if (prototype == W42 && !incompleteW42Allowed()) {
      LeiosPrototype already = ARMED.get();
      if (already == W42) {
        return;
      }
      if (already != null) {
        refuseRearm(already, prototype);
      }
      throw new IllegalStateException(
          "the Leios prototype generation W42 is recognised, not yet supported by this build:"
              + " the w42 deltas are not complete, and running the former W41 rules on a W42"
              + " network would fork off it. Refusing to start until W42-10. A dev or test"
              + " process may arm it early with -D"
              + ALLOW_INCOMPLETE_W42
              + "=true");
    }
    LeiosPrototype previous = ARMED.compareAndExchange(null, prototype);
    if (previous != null && previous != prototype) {
      refuseRearm(previous, prototype);
    }
    // After a successful arm only. A refused W42 call threw above and leaves the key set alone.
    if (prototype.atLeast(W42)) {
      PParamUpdateGrammar.useWiderUpdateKeys(true);
    } else {
      PParamUpdateGrammar.useWiderUpdateKeys(false);
      DijkstraW41Parameters.clearInitialEntries();
    }
  }

  /** {@code true} only when {@link #ALLOW_INCOMPLETE_W42} is exactly {@code true}. */
  public static boolean incompleteW42Allowed() {
    return Boolean.parseBoolean(System.getProperty(ALLOW_INCOMPLETE_W42));
  }

  private static void refuseRearm(LeiosPrototype previous, LeiosPrototype prototype) {
    throw new IllegalStateException(
        "the Leios prototype generation is already armed as "
            + previous
            + " and cannot be re-armed as "
            + prototype
            + " — one process speaks one wire generation");
  }

  /**
   * Drop the armed generation. <b>Tests only</b>: production arms exactly once, at boot. Kept
   * public because the dual-mode tests live in ledger-dijkstra, consensus and node-app, none of
   * which share a package with this class.
   */
  public static void resetForTesting() {
    ARMED.set(null);
    PParamUpdateGrammar.useWiderUpdateKeys(false);
    DijkstraW41Parameters.clearInitialEntries();
  }

  /**
   * The generation a dijkstra-genesis declares from its top-level key count. {@value
   * #W36_GENESIS_KEYS} is {@link #W36}, {@value #W42_GENESIS_KEYS} is {@link #W42}. Any other count
   * is refused: it is not {@link #NONE} (that state is a boot without {@code --leios}) and it is
   * not a retired generation.
   */
  public static LeiosPrototype forDijkstraKeyCount(int topLevelKeys) {
    if (topLevelKeys == W36_GENESIS_KEYS) {
      return W36;
    }
    if (topLevelKeys == W42_GENESIS_KEYS) {
      return W42;
    }
    throw new IllegalArgumentException(
        "a dijkstra-genesis with "
            + topLevelKeys
            + " top-level keys declares no supported Leios generation: "
            + W36_GENESIS_KEYS
            + " keys is W36 and "
            + W42_GENESIS_KEYS
            + " keys is W42");
  }

  /**
   * Refuse a {@link #PROPERTY} value that contradicts {@code detected}. An unset property agrees
   * with whatever the genesis declared.
   */
  public static void requireAssertionAgrees(LeiosPrototype detected) {
    Optional<LeiosPrototype> asserted = resolveOverride(System.getProperty(PROPERTY));
    if (asserted.isPresent() && asserted.get() != detected) {
      throw new IllegalStateException(
          "-D"
              + PROPERTY
              + " asserts "
              + asserted.get()
              + " but the dijkstra-genesis declares "
              + detected
              + " ("
              + W36_GENESIS_KEYS
              + " top-level keys is W36, "
              + W42_GENESIS_KEYS
              + " is W42). Refusing to start");
    }
  }

  /**
   * Parse a {@link #PROPERTY} value: {@code null}/blank ⇒ no assertion; {@code w36}/{@code w42}
   * (any case, surrounding blanks ignored) ⇒ that generation; anything else, including {@code w35}
   * and {@code w41}, throws.
   */
  public static Optional<LeiosPrototype> resolveOverride(String value) {
    if (value == null || value.isBlank()) {
      return Optional.empty();
    }
    return switch (value.trim().toLowerCase(Locale.ROOT)) {
      case "w36", "2026w36", "prototype-2026w36" -> Optional.of(W36);
      case "w42", "2026w42", "rc-2026w42" -> Optional.of(W42);
      default ->
          throw new IllegalArgumentException(
              "-D" + PROPERTY + " may only assert \"w36\" or \"w42\", but was \"" + value + "\"");
    };
  }
}
