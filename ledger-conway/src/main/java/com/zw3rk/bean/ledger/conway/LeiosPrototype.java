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
 * <p>The kept generations are {@link #W42} and {@link #W49}. {@link #NONE} is not a generation: a
 * mainnet, preview or preprod node without {@code --leios} answers it from {@link #active()}, so
 * {@code atLeast(W42)} stays false.
 *
 * <p>A {@code --leios} boot reads the generation from {@code dijkstra-genesis.json}: a {@value
 * #W42_GENESIS_KEYS}-key document carrying {@code refInputsCostPerMultiAssetPolicy} is {@link
 * #W42}, carrying {@code refInputsCostPerMultiAssetByte} it is {@link #W49} (see {@link
 * #forDijkstraDocument}); any other shape (including the retired 16-key {@code prototype-2026w36}
 * shape) is refused. {@code -Dcardano.bean.leios.prototype}, when set, may only assert that
 * document. A contradiction refuses boot. The property does not select a generation, and {@link
 * #active()} does not read it.
 *
 * <p>{@link #W42} and {@link #W49} are supported. {@link #arm(LeiosPrototype)} accepts either. The
 * boot banner names them {@code rc-2026w42} and {@code rc-2026w49}.
 *
 * <p>The constants are declared {@code NONE}, then {@code W42}, then {@code W49}. A rule a
 * generation introduced and its successors kept is tested with {@link #atLeast(LeiosPrototype)}.
 */
public enum LeiosPrototype {

  /**
   * No Leios generation. The answer {@link #active()} gives when the boot sequence has not armed
   * one. Ordered below every generation, so {@code NONE.atLeast(W42)} is false. Conway rules are
   * the {@code !atLeast(W42)} arms, which this state takes.
   */
  NONE,

  /**
   * {@code rc-2026w42}, the 2026-10-18 Musashi generation. A {@value #W42_GENESIS_KEYS}-key
   * dijkstra-genesis carrying {@code refInputsCostPerMultiAssetPolicy} declares it (see {@link
   * #forDijkstraDocument}). {@link #arm(LeiosPrototype)} accepts it. The boot banner names it
   * {@code rc-2026w42}.
   */
  W42,

  /**
   * {@code rc-2026w49}, the 2026-12-04 Musashi respin (ouroboros-leios {@code b7e5a9447}). The node
   * drops the prototype wire and certificate formats for the {@code leios-main} ones and cannot
   * talk to prototype nodes. A dijkstra-genesis with {@value #W42_GENESIS_KEYS} top-level keys
   * whose ref-inputs cost basis is per-multi-asset-byte ({@code refInputsCostPerMultiAssetByte},
   * cardano-ledger <a href="https://github.com/IntersectMBO/cardano-ledger/pull/6263">#6263</a>)
   * declares it — see {@link #forDijkstraDocument}. {@link #arm(LeiosPrototype)} accepts it.
   */
  W49;

  /** Top-level keys in a W42 dijkstra-genesis (the 24-key document). */
  public static final int W42_GENESIS_KEYS = 24;

  /**
   * Whether this generation is {@code other} or a later one. {@code NONE.atLeast(W42)} does not
   * hold. The comparison follows the declaration order.
   */
  public boolean atLeast(LeiosPrototype other) {
    return compareTo(java.util.Objects.requireNonNull(other, "other")) >= 0;
  }

  /**
   * Optional assertion. {@code w42} (or its {@code w43}/{@code w44}/{@code w45} aliases), or {@code
   * w49}; unset lets the genesis decide. {@code w35}, {@code w36} and {@code w41} are retired
   * generations of earlier builds. Anything else throws. This property does not arm {@link #W42} or
   * {@link #W49}.
   */
  public static final String PROPERTY = "cardano.bean.leios.prototype";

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
   * throws. {@link #NONE} may be armed by a test. A {@code --leios} boot arms {@link #W42} or
   * {@link #W49} from the dijkstra-genesis document (see {@link #forDijkstraDocument}).
   */
  public static void arm(LeiosPrototype prototype) {
    if (prototype == null) {
      throw new IllegalArgumentException("the Leios prototype generation must not be null");
    }
    LeiosPrototype previous = ARMED.compareAndExchange(null, prototype);
    if (previous != null && previous != prototype) {
      refuseRearm(previous, prototype);
    }
    // After a successful arm only. A conflicting re-arm threw above and leaves the key set alone.
    if (prototype.atLeast(W42)) {
      PParamUpdateGrammar.useWiderUpdateKeys(true);
    } else {
      PParamUpdateGrammar.useWiderUpdateKeys(false);
      DijkstraW41Parameters.clearInitialEntries();
    }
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
   * #W42_GENESIS_KEYS} is {@link #W42}. Any other count — including the retired 16-key {@code
   * prototype-2026w36} shape — is refused: it is not {@link #NONE} (that state is a boot without
   * {@code --leios}).
   *
   * <p>Both W42 and W49 carry 24 keys, so the count alone cannot tell them apart: {@link
   * #forDijkstraDocument} refines a 24-key document by its ref-inputs cost-basis key. This method
   * stays for the count-only callers (tests, banners) and answers the older generation.
   */
  public static LeiosPrototype forDijkstraKeyCount(int topLevelKeys) {
    if (topLevelKeys == W42_GENESIS_KEYS) {
      return W42;
    }
    throw new IllegalArgumentException(
        "a dijkstra-genesis with "
            + topLevelKeys
            + " top-level keys declares no supported Leios generation: only the "
            + W42_GENESIS_KEYS
            + "-key rc-2026w42/w49 dijkstra-genesis.json is supported (W42, W49)");
  }

  /**
   * The generation a dijkstra-genesis document declares, from its top-level key <b>names</b>. A
   * document with {@value #W42_GENESIS_KEYS} keys carrying {@code refInputsCostPerMultiAssetByte}
   * is {@link #W49} (cardano-ledger <a
   * href="https://github.com/IntersectMBO/cardano-ledger/pull/6263">#6263</a> replaced the
   * per-policy key with the per-multi-asset-byte one); carrying {@code
   * refInputsCostPerMultiAssetPolicy} it is {@link #W42}. Any other shape — the wrong count, both
   * keys, or neither — is refused.
   */
  public static LeiosPrototype forDijkstraDocument(java.util.Set<String> topLevelKeys) {
    java.util.Objects.requireNonNull(topLevelKeys, "topLevelKeys");
    if (topLevelKeys.size() != W42_GENESIS_KEYS) {
      return forDijkstraKeyCount(topLevelKeys.size());
    }
    boolean perByte = topLevelKeys.contains("refInputsCostPerMultiAssetByte");
    boolean perPolicy = topLevelKeys.contains("refInputsCostPerMultiAssetPolicy");
    if (perByte == perPolicy) {
      throw new IllegalArgumentException(
          "a 24-key dijkstra-genesis declares no supported Leios generation: it must carry"
              + " exactly one of refInputsCostPerMultiAssetByte (W49) and"
              + " refInputsCostPerMultiAssetPolicy (W42)");
    }
    return perByte ? W49 : W42;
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
              + W42_GENESIS_KEYS
              + " top-level keys with the matching cost-basis key). Refusing to start");
    }
  }

  /**
   * Parse a {@link #PROPERTY} value: {@code null}/blank ⇒ no assertion; {@code w42} (any case,
   * surrounding blanks ignored) ⇒ that generation, where {@code w43}, {@code 2026w43}, {@code
   * rc-2026w43}, {@code w44}, {@code 2026w44}, {@code rc-2026w44}, {@code w45}, {@code 2026w45} and
   * {@code rc-2026w45} are aliases for the same W42 line; {@code w49} (and {@code 2026w49}, {@code
   * rc-2026w49}) ⇒ {@link #W49}; anything else, including the retired {@code w35}, {@code w36} and
   * {@code w41} names, throws.
   */
  public static Optional<LeiosPrototype> resolveOverride(String value) {
    if (value == null || value.isBlank()) {
      return Optional.empty();
    }
    return switch (value.trim().toLowerCase(Locale.ROOT)) {
      // rc-2026w43 is byte- and rule-identical to the W42 line (owner decision 2026-10-26), and
      // rc-2026w44 changes no genesis, wire or ledger rule (its CHANGELOG: "no resync, no respin.
      // Databases and wire formats are unchanged"): the w43 and w44 names assert the same 24-key
      // genesis and arm the same W42. What w44 changed in behaviour (the governed vote window)
      // bean follows from the protocol parameters, not from this name. rc-2026w45 likewise
      // (its CHANGELOG: "No resync, no respin"; consensus-internal changes only).
      case "w42",
          "2026w42",
          "rc-2026w42",
          "w43",
          "2026w43",
          "rc-2026w43",
          "w44",
          "2026w44",
          "rc-2026w44",
          "w45",
          "2026w45",
          "rc-2026w45" ->
          Optional.of(W42);
      case "w49", "2026w49", "rc-2026w49" -> Optional.of(W49);
      default ->
          throw new IllegalArgumentException(
              "-D"
                  + PROPERTY
                  + " may only assert \"w42\" (or its aliases \"w43\", \"w44\", \"w45\") or"
                  + " \"w49\", but was \""
                  + value
                  + "\"");
    };
  }
}
