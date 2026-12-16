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
 * #W42_GENESIS_KEYS}-key document carrying {@value #W42_MULTI_ASSET_POLICY_KEY} is {@link #W42};
 * the same count carrying {@value #W49_MULTI_ASSET_BYTE_KEY} is {@link #W49} (the Musashi respin
 * renamed that key, cardano-ledger #6290 / cardano-cli #1490). Any other count (including the
 * retired 16-key {@code prototype-2026w36} shape) is refused. {@code
 * -Dcardano.bean.leios.prototype}, when set, may only assert that reading. A contradiction refuses
 * boot. The property does not select a generation, and {@link #active()} does not read it.
 *
 * <p>{@link #W42} and {@link #W49} are supported. {@link #arm(LeiosPrototype)} accepts either. The
 * boot banner names {@code rc-2026w42} and {@code rc-2026w49} respectively.
 *
 * <p><b>rc-2026w50 / W51 readiness (cardano-ledger #6326 audit).</b> W50 syncs the current Musashi
 * chain without a respin by reverting #6326, and W51 (with cardano-node 11.3) is expected to need
 * one, at which point bytestring decoders accept definite-length encodings only. {@link #W51}
 * exists for that generation and {@link #acceptsIndefiniteByteStrings()} is the switch: {@code W42}
 * and {@code W49} keep accepting indefinite byte strings for the current Musashi chain, {@code W51}
 * refuses them. No genesis or {@link #PROPERTY} assertion declares {@code W51} yet, and arming
 * stays exactly as it was — the default active prototype is unchanged.
 *
 * <p>The constants are declared {@code NONE}, then {@code W42}, then {@code W49}, then {@code W51}.
 * A rule a generation introduced and its successors kept is tested with {@link
 * #atLeast(LeiosPrototype)}.
 */
public enum LeiosPrototype {

  /**
   * No Leios generation. The answer {@link #active()} gives when the boot sequence has not armed
   * one. Ordered below every generation, so {@code NONE.atLeast(W42)} is false. Conway rules are
   * the {@code !atLeast(W42)} arms, which this state takes.
   */
  NONE,

  /**
   * {@code rc-2026w42}, the 2026-10-18 Musashi generation. A dijkstra-genesis with {@value
   * #W42_GENESIS_KEYS} top-level keys carrying {@value #W42_MULTI_ASSET_POLICY_KEY} declares it.
   * {@link #arm(LeiosPrototype)} accepts it. The boot banner names it {@code rc-2026w42}.
   */
  W42,

  /**
   * {@code rc-2026w49}, the 2026-12-04 Musashi respin generation (ouroboros-leios {@code
   * b7e5a9447}). A dijkstra-genesis with {@value #W42_GENESIS_KEYS} top-level keys carrying {@value
   * #W49_MULTI_ASSET_BYTE_KEY} instead declares it. The respin drops the prototype wire and
   * certificate formats for the {@code leios-main} ones (N2N V17 with the peras version-data field
   * at V17, the frozen LeiosNotify/LeiosFetch tag tables, sparse-bitmap transaction requests, raw
   * 32-byte vote/cert messages); a W49 node cannot talk to prototype nodes and bean arms exactly
   * one generation per process. The boot banner names it {@code rc-2026w49}.
   */
  W49,

  /**
   * {@code rc-2026w51}, the generation after the Musashi respin. It shares the {@link #W49} wire
   * and every W49 rule except the two this constant exists for: bytestring decoders refuse
   * indefinite-length encodings (cardano-ledger #6326, see {@link
   * #acceptsIndefiniteByteStrings()}), and a Plutus-legacy top-level transaction may declare a
   * zero withdrawal without draining its reward account (CIP-0159, cardano-ledger #6329). No
   * dijkstra-genesis declares it yet and {@link #arm(LeiosPrototype)} is not fed it at boot, so the
   * default active prototype stays {@link #W49}-era Musashi behaviour.
   */
  W51;

  /** Top-level keys in a W42 or W49 dijkstra-genesis (the 24-key document). */
  public static final int W42_GENESIS_KEYS = 24;

  /**
   * The rc-2026w41 parameter key the Musashi respin renamed: a 24-key dijkstra-genesis carrying
   * this key (and not {@link #W49_MULTI_ASSET_BYTE_KEY}) declares {@link #W42}.
   */
  public static final String W42_MULTI_ASSET_POLICY_KEY = "refInputsCostPerMultiAssetPolicy";

  /**
   * The renamed parameter key: a 24-key dijkstra-genesis carrying this key (and not {@link
   * #W42_MULTI_ASSET_POLICY_KEY}) declares {@link #W49} (cardano-ledger #6290, cardano-cli #1490
   * {@code --ref-inputs-cost-per-multi-asset-byte}; dijkstra.cddl {@code ? 55 : coin}).
   */
  public static final String W49_MULTI_ASSET_BYTE_KEY = "refInputsCostPerMultiAssetByte";

  /**
   * Whether this generation is {@code other} or a later one. {@code NONE.atLeast(W42)} does not
   * hold. The comparison follows the declaration order.
   */
  public boolean atLeast(LeiosPrototype other) {
    return compareTo(java.util.Objects.requireNonNull(other, "other")) >= 0;
  }

  /**
   * Whether a bytestring decoder of this generation accepts the indefinite-length encoding ({@code
   * 0x5f} … break). {@code true} below {@link #W51} (Musashi reads chunked strings; rc-2026w50
   * reverts #6326 to keep it so) and {@code false} from {@code W51} on, where cardano-ledger #6326
   * makes bytestring decoders definite-length only. Every Dijkstra decoder that consults this —
   * the exact {@code 0x5f} sites are listed in {@code DijkstraWitnessSet} (ledger-dijkstra) —
   * refuses chunked strings under {@code W51} and is unchanged below it.
   */
  public boolean acceptsIndefiniteByteStrings() {
    return !atLeast(W51);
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
   * {@link #W49} from the dijkstra-genesis key set.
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
   * The generation a dijkstra-genesis declares from its top-level key count and which of the two
   * multi-asset parameter keys it carries. {@value #W42_GENESIS_KEYS} keys with {@link
   * #W49_MULTI_ASSET_BYTE_KEY} is {@link #W49}; without it, it is {@link #W42} (the genesis parser
   * holds a 24-key document to exactly one of the two keys, so {@code false} here implies {@link
   * #W42_MULTI_ASSET_POLICY_KEY} on a well-formed document). Any other count — including the
   * retired 16-key {@code prototype-2026w36} shape — is refused: it is not {@link #NONE} (that
   * state is a boot without {@code --leios}).
   */
  public static LeiosPrototype forDijkstraKeys(int topLevelKeys, boolean hasMultiAssetByteKey) {
    if (topLevelKeys == W42_GENESIS_KEYS && hasMultiAssetByteKey) {
      return W49;
    }
    if (topLevelKeys == W42_GENESIS_KEYS && !hasMultiAssetByteKey) {
      return W42;
    }
    throw new IllegalArgumentException(
        "a dijkstra-genesis with "
            + topLevelKeys
            + " top-level keys declares no supported Leios generation: only the "
            + W42_GENESIS_KEYS
            + "-key rc-2026w42 ("
            + W42_MULTI_ASSET_POLICY_KEY
            + ") and rc-2026w49 ("
            + W49_MULTI_ASSET_BYTE_KEY
            + ") dijkstra-genesis.json documents are supported");
  }

  /**
   * The generation a dijkstra-genesis declares from its top-level key count alone: {@value
   * #W42_GENESIS_KEYS} is {@link #W42}. Kept for callers that predate the W49 key rename ({@link
   * #forDijkstraKeys} disambiguates a 24-key document). Any other count is refused.
   */
  public static LeiosPrototype forDijkstraKeyCount(int topLevelKeys) {
    return forDijkstraKeys(topLevelKeys, false);
  }

  /**
   * The generation a dijkstra-genesis document declares, from its top-level key <b>names</b>. The
   * same rule as {@link #forDijkstraKeys}, with the well-formedness check the count-and-flag form
   * leaves to the genesis parser made here: a {@value #W42_GENESIS_KEYS}-key document must carry
   * exactly one of {@link #W42_MULTI_ASSET_POLICY_KEY} ({@link #W42}) and {@link
   * #W49_MULTI_ASSET_BYTE_KEY} ({@link #W49}); both or neither is refused, as is any other count.
   */
  public static LeiosPrototype forDijkstraDocument(java.util.Set<String> topLevelKeys) {
    java.util.Objects.requireNonNull(topLevelKeys, "topLevelKeys");
    if (topLevelKeys.size() != W42_GENESIS_KEYS) {
      return forDijkstraKeyCount(topLevelKeys.size());
    }
    boolean perByte = topLevelKeys.contains(W49_MULTI_ASSET_BYTE_KEY);
    boolean perPolicy = topLevelKeys.contains(W42_MULTI_ASSET_POLICY_KEY);
    if (perByte == perPolicy) {
      throw new IllegalArgumentException(
          "a 24-key dijkstra-genesis declares no supported Leios generation: it must carry"
              + " exactly one of "
              + W49_MULTI_ASSET_BYTE_KEY
              + " (W49) and "
              + W42_MULTI_ASSET_POLICY_KEY
              + " (W42)");
    }
    return forDijkstraKeys(topLevelKeys.size(), perByte);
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
              + " top-level keys with "
              + (detected == W49 ? W49_MULTI_ASSET_BYTE_KEY : W42_MULTI_ASSET_POLICY_KEY)
              + " is "
              + detected
              + "). Refusing to start");
    }
  }

  /**
   * Parse a {@link #PROPERTY} value: {@code null}/blank ⇒ no assertion; {@code w42} (any case,
   * surrounding blanks ignored) ⇒ that generation, where {@code w43}, {@code 2026w43}, {@code
   * rc-2026w43}, {@code w44}, {@code 2026w44}, {@code rc-2026w44}, {@code w45}, {@code 2026w45} and
   * {@code rc-2026w45} are aliases for the same W42 line; {@code w49}, {@code 2026w49} and {@code
   * rc-2026w49} assert the W49 line; anything else, including the retired {@code w35}, {@code w36}
   * and {@code w41} names, throws.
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
      // rc-2026w49: the Musashi respin (ouroboros-leios b7e5a9447, magic 164). Asserts a 24-key
      // dijkstra-genesis carrying refInputsCostPerMultiAssetByte; a 24-key document carrying
      // refInputsCostPerMultiAssetPolicy instead (W42) refuses boot via
      // requireAssertionAgrees, since a W49 wire cannot talk to that network.
      case "w49", "2026w49", "rc-2026w49" -> Optional.of(W49);
      default ->
          throw new IllegalArgumentException(
              "-D"
                  + PROPERTY
                  + " may only assert \"w42\" (or its aliases \"w43\", \"w44\", \"w45\") or \"w49\""
                  + " (or its aliases \"2026w49\", \"rc-2026w49\"), but was \""
                  + value
                  + "\"");
    };
  }
}
