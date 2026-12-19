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
import com.zw3rk.bean.cbor.TxPartGrammar;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Which Ouroboros Leios generation this node speaks.
 *
 * <p>The kept generations are {@link #W42}, {@link #W49} and {@link #W51}. {@link #NONE} is not a
 * generation: a mainnet, preview or preprod node without {@code --leios} answers it from {@link
 * #active()}, so {@code atLeast(W42)} stays false.
 *
 * <p>A {@code --leios} boot reads the generation from {@code dijkstra-genesis.json}: a {@value
 * #W42_GENESIS_KEYS}-key document carrying {@value #W42_MULTI_ASSET_POLICY_KEY} is {@link #W42};
 * the same count carrying {@value #W49_MULTI_ASSET_BYTE_KEY} is {@link #W49} (the Musashi respin
 * renamed that key, cardano-ledger #6290 / cardano-cli #1490). Any other count (including the
 * retired 16-key {@code prototype-2026w36} shape) is refused. {@code
 * -Dcardano.bean.leios.prototype}, when set, may only assert that reading, except that {@code w51}
 * lifts a W49 reading to W51 ({@link #reconcile}). A contradiction refuses boot. {@link #active()}
 * does not read the property.
 *
 * <p>{@link #W42}, {@link #W49} and {@link #W51} are supported. {@link #arm(LeiosPrototype)}
 * accepts any of them. The boot banner names {@code rc-2026w42}, {@code rc-2026w49} and {@code
 * rc-2026w51} respectively.
 *
 * <p><b>rc-2026w51 (owner decision 2026-12-19).</b> IOG respun Musashi on 2026-12-18 (systemStart
 * 2026-12-18T00:00:00Z) on rc-2026w51 (ouroboros-leios {@code c1bef9dc} → cardano-node {@code
 * 644be620} → cardano-ledger {@code 8261c3ff4}). Its dijkstra-genesis has the W49 key set, so the
 * key set cannot tell the two apart. {@link #W51} is therefore armed by {@link #forGenesis}: a
 * W49-keyed genesis on network magic {@value #MUSASHI_NETWORK_MAGIC} whose shelley-genesis {@code
 * systemStart} is at or after {@link #W51_SYSTEM_START}. {@code -D}{@value #PROPERTY}{@code =w51}
 * forces it on any W49-keyed genesis (a devnet of the W51 release); {@code w49} on a genesis the
 * date rule reads as W51 refuses boot (see {@link #reconcile}). {@link
 * #acceptsIndefiniteByteStrings()} is what W51 changes (cardano-ledger #6326); see {@link
 * #zeroWithdrawalsInLegacyMode()} for why CIP-0159 is <em>not</em> part of it.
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
   * {@code rc-2026w51}, the 2026-12-18 Musashi respin generation (ouroboros-leios {@code c1bef9dc},
   * cardano-node {@code 644be620}, cardano-ledger {@code 8261c3ff4}). It shares the {@link #W49}
   * wire, genesis key set and every W49 rule except one: typed byte and text strings refuse the
   * indefinite-length encoding at decoder version 12 too (cardano-ledger #6326, see {@link
   * #acceptsIndefiniteByteStrings()}). {@link #forGenesis} arms it from the network's own genesis
   * (magic {@value #MUSASHI_NETWORK_MAGIC}, systemStart ≥ {@link #W51_SYSTEM_START}); the boot
   * banner names it {@code rc-2026w51}.
   */
  W51;

  /** The Musashi (Leios testnet) network magic, the one network the W51 date rule reads. */
  public static final long MUSASHI_NETWORK_MAGIC = 164;

  /**
   * The systemStart of the rc-2026w51 Musashi respin ({@code book.play.dev.cardano.org}
   * environments-pre/leios shelley-genesis, byron {@code startTime} 1797552000). A W49-keyed
   * magic-164 genesis starting at or after this instant is {@link #W51} (owner decision
   * 2026-12-19).
   */
  public static final Instant W51_SYSTEM_START = Instant.parse("2026-12-18T00:00:00Z");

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
   * Whether a Plutus-legacy top-level transaction may withdraw zero from a reward account without
   * draining it (CIP-0159, cardano-ledger issue #6329, fixed by PR #6362 {@code df89a0763}). {@code
   * false} for every generation bean knows, {@link #W51} included: #6362 merged 2026-12-17T10:45Z,
   * 14 commits after the rc-2026w51 ledger pin {@code 8261c3ff4} (cardano-node {@code 644be620}
   * {@code cabal.project:194-197}), whose {@code Dijkstra/Rules/Entities.hs:399-409} still fails
   * {@code WithdrawalAmountsInexactInLegacyMode} on any non-draining amount, zero included. A W51
   * node therefore refuses such a transaction; a bean that accepted it would forge a block the
   * network rejects. Flip this when a generation whose ledger pin contains #6362 is added.
   */
  public boolean zeroWithdrawalsInLegacyMode() {
    return false;
  }

  /**
   * Optional assertion. {@code w42} (or its {@code w43}/{@code w44}/{@code w45} aliases), {@code
   * w49} or {@code w51}; unset lets the genesis decide. {@code w42} and {@code w49} may only agree
   * with the genesis; {@code w51} forces {@link #W51} on a W49-keyed genesis (owner decision
   * 2026-12-19, see {@link #reconcile}). {@code w35}, {@code w36} and {@code w41} are retired
   * generations of earlier builds. Anything else throws.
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
    // cardano-ledger #6326: from W51 the typed string positions of every transaction part refuse
    // the chunked form at decoder version 12 too (TxPartGrammar is the walk every envelope,
    // closure entry and block body goes through).
    TxPartGrammar.useDefiniteStringsAtEveryVersion(!prototype.acceptsIndefiniteByteStrings());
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
    TxPartGrammar.useDefiniteStringsAtEveryVersion(false);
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
   * The generation a network's own genesis declares: {@code keyLine} is what the dijkstra-genesis
   * key set says ({@link #forDijkstraKeys}); a {@link #W49} key set on network magic {@value
   * #MUSASHI_NETWORK_MAGIC} whose shelley-genesis {@code systemStart} is at or after {@link
   * #W51_SYSTEM_START} is {@link #W51} (the rc-2026w51 respin kept the W49 key set). Every other
   * input returns {@code keyLine} unchanged, so a W42 genesis, a W49 Musashi chain started before
   * the respin, and a devnet on another magic keep their key-set reading.
   *
   * @param systemStart the shelley-genesis {@code systemStart}; {@code null} keeps {@code keyLine}
   */
  public static LeiosPrototype forGenesis(
      LeiosPrototype keyLine, long networkMagic, Instant systemStart) {
    java.util.Objects.requireNonNull(keyLine, "keyLine");
    if (keyLine == W49
        && networkMagic == MUSASHI_NETWORK_MAGIC
        && systemStart != null
        && !systemStart.isBefore(W51_SYSTEM_START)) {
      return W51;
    }
    return keyLine;
  }

  /**
   * The generation to arm, given what the genesis declares ({@code detected}, from {@link
   * #forGenesis}) and an optional {@link #PROPERTY} value:
   *
   * <ul>
   *   <li>unset: {@code detected};
   *   <li>{@code w51} on a W49-keyed genesis ({@code detected} {@link #W49} or {@link #W51}):
   *       {@link #W51} — the owner's explicit force, for a W51-release devnet the date rule does
   *       not cover;
   *   <li>{@code w49} where the date rule read {@link #W51}: refused. A W49 reading of the respun
   *       chain accepts chunked strings the W51 network rejects, so a producer could forge blocks
   *       the network orphans; fail closed rather than let the flag silently weaken the decoder;
   *   <li>any other assertion that differs from {@code detected}: refused (the key set decides W42
   *       versus W49; no flag crosses that line).
   * </ul>
   *
   * @throws IllegalStateException when the assertion contradicts the genesis
   */
  public static LeiosPrototype reconcile(LeiosPrototype detected, String propertyValue) {
    java.util.Objects.requireNonNull(detected, "detected");
    Optional<LeiosPrototype> asserted = resolveOverride(propertyValue);
    if (asserted.isEmpty() || asserted.get() == detected) {
      return detected;
    }
    if (asserted.get() == W51 && detected == W49) {
      return W51;
    }
    throw new IllegalStateException(
        "-D"
            + PROPERTY
            + " asserts "
            + asserted.get()
            + " but the genesis declares "
            + detected
            + " ("
            + describeDetection(detected)
            + "). Refusing to start");
  }

  private static String describeDetection(LeiosPrototype detected) {
    return switch (detected) {
      case W51 ->
          W42_GENESIS_KEYS
              + " top-level keys with "
              + W49_MULTI_ASSET_BYTE_KEY
              + " on magic "
              + MUSASHI_NETWORK_MAGIC
              + " with systemStart at or after "
              + W51_SYSTEM_START
              + " is W51; only -D"
              + PROPERTY
              + "=w51 or no assertion may run it";
      case W49 ->
          W42_GENESIS_KEYS
              + " top-level keys with "
              + W49_MULTI_ASSET_BYTE_KEY
              + " is W49 (or W51 with -D"
              + PROPERTY
              + "=w51)";
      case W42 ->
          W42_GENESIS_KEYS + " top-level keys with " + W42_MULTI_ASSET_POLICY_KEY + " is W42";
      case NONE -> "no Leios generation";
    };
  }

  /** {@link #reconcile(LeiosPrototype, String)} against the {@link #PROPERTY} system property. */
  public static LeiosPrototype reconcile(LeiosPrototype detected) {
    return reconcile(detected, System.getProperty(PROPERTY));
  }

  /**
   * Refuse a {@link #PROPERTY} value that contradicts {@code detected}. An unset property agrees
   * with whatever the genesis declared; {@code w51} agrees with a W49 key set (it forces W51 — a
   * caller that must honour the force arms {@link #reconcile(LeiosPrototype)}'s answer instead).
   */
  public static void requireAssertionAgrees(LeiosPrototype detected) {
    reconcile(detected);
  }

  /**
   * Parse a {@link #PROPERTY} value: {@code null}/blank ⇒ no assertion; {@code w42} (any case,
   * surrounding blanks ignored) ⇒ that generation, where {@code w43}, {@code 2026w43}, {@code
   * rc-2026w43}, {@code w44}, {@code 2026w44}, {@code rc-2026w44}, {@code w45}, {@code 2026w45} and
   * {@code rc-2026w45} are aliases for the same W42 line; {@code w49}, {@code 2026w49} and {@code
   * rc-2026w49} assert the W49 line; {@code w51}, {@code 2026w51} and {@code rc-2026w51} name W51;
   * anything else, including the retired {@code w35}, {@code w36} and {@code w41} names and the
   * unreleased {@code w50}, throws.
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
      // rc-2026w51: the 2026-12-18 Musashi respin. Same key set as W49; forces W51 on a W49-keyed
      // genesis (reconcile), which the magic-164 date rule also reaches without the flag.
      case "w51", "2026w51", "rc-2026w51" -> Optional.of(W51);
      default ->
          throw new IllegalArgumentException(
              "-D"
                  + PROPERTY
                  + " may only assert \"w42\" (or its aliases \"w43\", \"w44\", \"w45\"), \"w49\""
                  + " (or its aliases \"2026w49\", \"rc-2026w49\") or \"w51\" (or its aliases"
                  + " \"2026w51\", \"rc-2026w51\"), but was \""
                  + value
                  + "\"");
    };
  }
}
