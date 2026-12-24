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
 * <p>The kept generations are {@link #W42}, {@link #W49}, {@link #W51} and {@link #W51A}. {@link
 * #NONE} is not a generation: a mainnet, preview or preprod node without {@code --leios} answers it
 * from {@link #active()}, so {@code atLeast(W42)} stays false.
 *
 * <p>A {@code --leios} boot reads the generation from {@code dijkstra-genesis.json}: a {@value
 * #W42_GENESIS_KEYS}-key document carrying {@value #W42_MULTI_ASSET_POLICY_KEY} is {@link #W42};
 * the same count carrying {@value #W49_MULTI_ASSET_BYTE_KEY} is {@link #W49} (the Musashi respin
 * renamed that key, cardano-ledger #6290 / cardano-cli #1490), lifted further by the date rule in
 * {@link #forGenesis}. Any other count (including the retired 16-key {@code prototype-2026w36}
 * shape) is refused. {@code -Dcardano.bean.leios.prototype}, when set, may only assert that
 * reading, except that {@code w51} lifts a W49 reading to W51 and {@code w51a} lifts a W49 or W51
 * reading to W51A ({@link #reconcile}). A contradiction refuses boot. {@link #active()} does not
 * read the property.
 *
 * <p>{@link #W42}, {@link #W49}, {@link #W51} and {@link #W51A} are supported. {@link
 * #arm(LeiosPrototype)} accepts any of them. The boot banner names {@code rc-2026w42}, {@code
 * rc-2026w49}, {@code rc-2026w51} and {@code rc-2026w51a} respectively.
 *
 * <p><b>rc-2026w51 (owner decision 2026-12-19).</b> IOG respun Musashi on 2026-12-18 (systemStart
 * 2026-12-18T00:00:00Z) on rc-2026w51 (ouroboros-leios {@code c1bef9dc} → cardano-node {@code
 * 644be620} → cardano-ledger {@code 8261c3ff4}). Its dijkstra-genesis has the W49 key set, so the
 * key set cannot tell the two apart. {@link #forGenesis} reads it from the network's own genesis: a
 * W49-keyed genesis on network magic {@value #MUSASHI_NETWORK_MAGIC} whose shelley-genesis {@code
 * systemStart} is at or after {@link #W51_SYSTEM_START} — {@link #W51} while rc-2026w51 was the
 * live pin, {@link #W51A} now that rc-2026w51a replaced it on the same genesis (below). {@code
 * -D}{@value #PROPERTY}{@code =w51} forces W51 on any W49-keyed genesis (a devnet of the W51
 * release); {@code w49} or {@code w51} on a genesis the date rule reads as W51A refuses boot (see
 * {@link #reconcile}). {@link #acceptsIndefiniteByteStrings()} is what W51 changes (cardano-ledger
 * #6326).
 *
 * <p><b>rc-2026w51a / cardano-node 11.3.0 (drop-in replacement).</b> cardano-node {@code 11.3.0}
 * (cardano-ledger-dijkstra {@code 0.6.0.0}) replaces rc-2026w51 on the <em>same</em> Musashi
 * genesis (magic 164, systemStart 2026-12-18T00:00:00Z, no respin or resync) and adds four ledger
 * rules on top of the W51 pin: zero withdrawals in legacy mode (CIP-0159, cardano-ledger #6362),
 * {@code StartingAccountBalanceIntervalsNotSupported} for PlutusV1–V3 (#6382), cleanup of retired
 * stake pools' governance votes at the epoch boundary (#6379), and the {@code Word16} transaction
 * count cap on the {@code DijkstraBlockBody} / {@code DijkstraEbReferences} decoders (#6365). The
 * date rule that armed {@link #W51} now arms {@link #W51A} — the chain the flagless boot reads is
 * the 11.3.0 chain — while an explicit {@code =w51} keeps the rc-2026w51 pin on a W49 key set. See
 * {@link #zeroWithdrawalsInLegacyMode()} and its three sibling predicates.
 *
 * <p>The constants are declared {@code NONE}, then {@code W42}, then {@code W49}, then {@code W51},
 * then {@code W51A}, then {@code V12_0} (cardano-node 12.0.0). A rule a generation introduced and
 * its successors kept is tested with {@link #atLeast(LeiosPrototype)}.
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
   * #acceptsIndefiniteByteStrings()}). An explicit {@code =w51} forces it on a W49 key set (a
   * devnet of the rc-2026w51 release); {@link #forGenesis} no longer returns it — the 2026-12-18
   * Musashi genesis the date rule reads is, since the drop-in replacement, {@link #W51A}. The boot
   * banner names it {@code rc-2026w51}.
   */
  W51,

  /**
   * {@code rc-2026w51a}, cardano-node {@code 11.3.0} (cardano-ledger-dijkstra {@code 0.6.0.0}): the
   * drop-in replacement for {@link #W51} on the same 2026-12-18 Musashi genesis (magic {@value
   * #MUSASHI_NETWORK_MAGIC}, systemStart ≥ {@link #W51_SYSTEM_START}, no respin or resync), adding
   * the four rules of cardano-ledger #6362, #6382, #6379 and #6365 — see {@link
   * #zeroWithdrawalsInLegacyMode()} and its sibling predicates. {@link #forGenesis} arms it from
   * the network's own genesis; {@code =w51a} forces it on a W49 key set and on an explicit W51
   * reading. The boot banner names it {@code rc-2026w51a}.
   */
  W51A,

  /**
   * {@code cardano-node 12.0.0} (cardano-ledger #6381): the released Dijkstra generation. The Leios
   * committee is selected from the {@code PoolDistr} — only pools with at least one delegator are
   * candidates ({@code calculatePoolDistr'}'s {@code spssNumDelegators > 0} guard feeds {@code
   * leiosCandidates}) — so a zero-delegator pool that {@link #W51A} seats is <em>not</em> seated
   * here, and {@code queryLeiosCommittee} reports each seat's real pool id (upstream filled a fake
   * zero pool id before #6381). {@link #W51A} keeps the 11.3.0 behaviour unchanged: live Musashi
   * (magic 164, {@link #W51_SYSTEM_START}) still arms {@code W51A} from {@link #forGenesis}; {@code
   * V12_0} is forced explicitly ({@code -Dcardano.bean.leios.prototype=v12.0}) on a W49/W51/W51A
   * reading for Preview/Preprod/Mainnet PV12 and the post-respin Musashi, whose genesis dates are
   * not bean's to guess. The boot log names the armed generation ({@code V12_0}).
   */
  V12_0;

  /** The Musashi (Leios testnet) network magic, the one network the W51 date rule reads. */
  public static final long MUSASHI_NETWORK_MAGIC = 164;

  /**
   * The systemStart of the rc-2026w51 Musashi respin ({@code book.play.dev.cardano.org}
   * environments-pre/leios shelley-genesis, byron {@code startTime} 1797552000). A W49-keyed
   * magic-164 genesis starting at or after this instant is {@link #W51A} since rc-2026w51a replaced
   * rc-2026w51 on this genesis (owner decision 2026-12-19, superseded by the 11.3.0 drop-in).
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
   * true} from {@link #W51A} on — the cardano-node 11.3.0 pin (cardano-ledger-dijkstra {@code
   * 0.6.0.0}) contains #6362, whose {@code validateWithdrawalsAgainstCurrentAccounts} now
   * categorises with {@code nonZeroWithdrawalsThatDoNotDrainAccounts}: a zero top-level withdrawal
   * is allowed whatever the account balance (registered account, balance unchanged), an
   * unregistered account still fails {@code WithdrawalsMissingAccounts}, and a positive amount that
   * does not drain still fails in legacy mode (renamed {@code
   * WithdrawalPositiveNonDrainingAmountsInLegacyMode}). Below W51A — {@link #W51} included, whose
   * rc-2026w51 ledger pin {@code 8261c3ff4} predates #6362 — every non-draining amount, zero
   * included, still fails {@code WithdrawalAmountsInexactInLegacyMode}.
   */
  public boolean zeroWithdrawalsInLegacyMode() {
    return atLeast(W51A);
  }

  /**
   * Whether a top-level transaction that runs a PlutusV1, V2 or V3 script is refused when its
   * {@code starting_account_balance_intervals} field is non-empty (cardano-ledger #6382, guard
   * {@code guardDijkstraFeaturesForPlutusV1toV3} in {@code Dijkstra/TxInfo.hs}). {@code true} from
   * {@link #W51A} on (cardano-ledger-dijkstra {@code 0.6.0.0}); the refusal is the new {@code
   * StartingAccountBalanceIntervalsNotSupported} context error (DijkstraContextError tag 22, the
   * following tags shifting by one). PlutusV4 scripts see the field and are never refused for it,
   * and an absent or empty field refuses nothing at any generation. Below W51A the rc-2026w51 pin
   * has no such refusal: its guard checks direct deposits, account balance intervals, required
   * top-level guards and script-hash guards only.
   */
  public boolean refusesStartingAccountBalanceIntervalsForLegacyPlutus() {
    return atLeast(W51A);
  }

  /**
   * Whether the Dijkstra epoch boundary's POOLREAP removes the votes of every stake pool retiring
   * at that boundary from all governance proposals ({@code
   * Cardano.Ledger.Dijkstra.Rules.PoolReap.poolReapTransition}, cardano-ledger #6379): {@code
   * gasStakePoolVotes} without the retiring pool ids, so a pool that retires and later re-registers
   * gets no vote back. {@code true} from {@link #W51A} on (cardano-ledger-dijkstra {@code
   * 0.6.0.0}); Conway's POOLREAP has no such cleanup in any pin, and below W51A a retired pool's
   * vote stays tabled (inert while the pool has no voting stake, live again on re-registration).
   */
  public boolean cleansRetiredStakePoolVotesAtBoundary() {
    return atLeast(W51A);
  }

  /**
   * Whether the Dijkstra block-body and EB-references decoders refuse more than {@code maxBound ::
   * Word16} ({@value #MAX_TXS_PER_BLOCK}, {@code TxIx} is a {@code Word16}) transactions
   * (cardano-ledger #6365: {@code guardMaxTxsPerBlock} in {@code DijkstraBlockBodyRaw} and {@code
   * DijkstraEbReferencesRaw} decoding, and in the EB builder). {@code true} from {@link #W51A} on
   * (cardano-ledger-dijkstra {@code 0.6.0.0}); below it the rc-2026w51 pin decodes any count the
   * surrounding size limits admit.
   */
  public boolean capsTransactionsPerBlockAtWord16Max() {
    return atLeast(W51A);
  }

  /**
   * Whether the Leios committee is selected from the {@code PoolDistr} — only pools with at least
   * one delegator are candidates (cardano-ledger #6381: {@code leiosCandidates} projects {@code
   * calculatePoolDistr snapshot}, whose {@code spssNumDelegators > 0} guard drops zero-delegator
   * pools). {@code true} from {@link #V12_0} on (cardano-node 12.0.0), and for {@link #NONE}: an
   * unarmed process is, since 12.0.0 released PV12/Dijkstra without {@code
   * ExperimentalHardForksEnabled}, a flagless 12.0.0 follower, so the committee it would serve or
   * verify against follows the released rule. {@link #W51A} (live Musashi on cardano-node 11.3.0)
   * keeps the pre-#6381 candidate set — every registered pool, zero delegators included — because
   * 12.0.0 rejects the 11.3 committee with {@code LeiosCertMalformedSigners} until Musashi respins;
   * the two rules must never be conflated in one process.
   */
  public boolean selectsLeiosCommitteeFromPoolDistr() {
    return this == NONE || atLeast(V12_0);
  }

  /**
   * {@code maxBound :: Word16}: the most transactions a Dijkstra block body or EB may carry
   * (#6365). The constant itself lives in {@link TxPartGrammar} (the cbor module every decoder site
   * can reach); this alias names it beside the predicate that arms it.
   */
  public static final int MAX_TXS_PER_BLOCK = TxPartGrammar.MAX_TXS_PER_BLOCK;

  /**
   * Optional assertion. {@code w42} (or its {@code w43}/{@code w44}/{@code w45} aliases), {@code
   * w49}, {@code w51} or {@code w51a}; unset lets the genesis decide. {@code w42} and {@code w49}
   * may only agree with the genesis; {@code w51} forces {@link #W51} on a W49-keyed genesis (owner
   * decision 2026-12-19) and {@code w51a} forces {@link #W51A} on a W49 key set or an explicit W51
   * reading (see {@link #reconcile}). {@code w35}, {@code w36} and {@code w41} are retired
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
    // cardano-ledger #6365: from W51A the Dijkstra block-body / EB-references decoders refuse
    // more than maxBound :: Word16 transactions (TxPartGrammar carries the switch to the
    // network-protocols decoder, which sits below this module).
    TxPartGrammar.useWord16TxCap(prototype.capsTransactionsPerBlockAtWord16Max());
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
    TxPartGrammar.useWord16TxCap(false);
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
   * #W51_SYSTEM_START} is {@link #W51A} (the rc-2026w51 respin kept the W49 key set, and
   * rc-2026w51a / cardano-node 11.3.0 replaced rc-2026w51 on that same genesis, so the flagless
   * boot arms the 11.3.0 rules). Every other input returns {@code keyLine} unchanged, so a W42
   * genesis, a W49 Musashi chain started before the respin, and a devnet on another magic keep
   * their key-set reading.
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
      return W51A;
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
   *   <li>{@code w51a} on a W49-keyed genesis ({@code detected} {@link #W49} or {@link #W51}):
   *       {@link #W51A} — the explicit force for a devnet of the 11.3.0 release the date rule does
   *       not cover;
   *   <li>{@code w49} or {@code w51} where the date rule read {@link #W51A}: refused. A W49 reading
   *       of the respun chain accepts chunked strings the W51 network rejects, and a W51 reading
   *       refuses the zero withdrawals, retired-pool vote cleanup and decoder cap the 11.3.0
   *       network applies — either way a producer could forge blocks the network orphans; fail
   *       closed rather than let the flag silently weaken the decoder;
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
    if (asserted.get() == W51A && (detected == W49 || detected == W51)) {
      return W51A;
    }
    if (asserted.get() == V12_0
        && (detected == W49 || detected == W51 || detected == W51A)) {
      return V12_0;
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
      case W51A ->
          W42_GENESIS_KEYS
              + " top-level keys with "
              + W49_MULTI_ASSET_BYTE_KEY
              + " on magic "
              + MUSASHI_NETWORK_MAGIC
              + " with systemStart at or after "
              + W51_SYSTEM_START
              + " is W51A (rc-2026w51a, cardano-node 11.3.0); -D"
              + PROPERTY
              + "=w51a runs it as-is and =v12.0 lifts it to V12_0 (12.0.0 rejects the 11.3"
              + " committee)";
      case W51 ->
          W42_GENESIS_KEYS
              + " top-level keys with "
              + W49_MULTI_ASSET_BYTE_KEY
              + " is W51 (an explicit =w51 reading; =w51a lifts it to W51A, =v12.0 to V12_0)";
      case W49 ->
          W42_GENESIS_KEYS
              + " top-level keys with "
              + W49_MULTI_ASSET_BYTE_KEY
              + " is W49 (or W51 with -D"
              + PROPERTY
              + "=w51, W51A with =w51a, or V12_0 with =v12.0)";
      case W42 ->
          W42_GENESIS_KEYS + " top-level keys with " + W42_MULTI_ASSET_POLICY_KEY + " is W42";
      case V12_0 ->
          W42_GENESIS_KEYS
              + " top-level keys with "
              + W49_MULTI_ASSET_BYTE_KEY
              + " is V12_0 (cardano-node 12.0.0, cardano-ledger #6381); only -D"
              + PROPERTY
              + "=v12.0 or no assertion may run it";
      case NONE -> "no Leios generation";
    };
  }

  /** {@link #reconcile(LeiosPrototype, String)} against the {@link #PROPERTY} system property. */
  public static LeiosPrototype reconcile(LeiosPrototype detected) {
    return reconcile(detected, System.getProperty(PROPERTY));
  }

  /**
   * Refuse a {@link #PROPERTY} value that contradicts {@code detected}. An unset property agrees
   * with whatever the genesis declared; {@code w51} agrees with a W49 key set (it forces W51) and
   * {@code w51a} with a W49 key set or an explicit W51 reading (it forces W51A — a caller that must
   * honour the force arms {@link #reconcile(LeiosPrototype)}'s answer instead).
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
   * {@code w51a}, {@code 2026w51a} and {@code rc-2026w51a} name W51A; anything else, including the
   * retired {@code w35}, {@code w36} and {@code w41} names and the unreleased {@code w50}, throws.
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
      // genesis (reconcile). The magic-164 date rule no longer reaches it (it reads W51A below).
      case "w51", "2026w51", "rc-2026w51" -> Optional.of(W51);
      // rc-2026w51a / cardano-node 11.3.0: the drop-in replacement on the same Musashi genesis.
      // Forces W51A on a W49 key set or an explicit W51 reading (reconcile).
      case "w51a", "2026w51a", "rc-2026w51a" -> Optional.of(W51A);
      // cardano-node 12.0.0: the released PV12/Dijkstra generation (cardano-ledger #6381 committee
      // from PoolDistr). Forces V12_0 on a W49/W51/W51A reading (reconcile); the live 11.3 Musashi
      // genesis still reads W51A flagless, so a respun 12.0.0 Musashi is asserted explicitly.
      case "v12.0", "12.0.0", "node-12.0.0", "v12_0", "12_0" -> Optional.of(V12_0);
      default ->
          throw new IllegalArgumentException(
              "-D"
                  + PROPERTY
                  + " may only assert \"w42\" (or its aliases \"w43\", \"w44\", \"w45\"), \"w49\""
                  + " (or its aliases \"2026w49\", \"rc-2026w49\"), \"w51\" (or its aliases"
                  + " \"2026w51\", \"rc-2026w51\"), \"w51a\" (or its aliases \"2026w51a\","
                  + " \"rc-2026w51a\") or \"v12.0\" (or its aliases \"12.0.0\", \"node-12.0.0\"),"
                  + " but was \""
                  + value
                  + "\"");
    };
  }
}
