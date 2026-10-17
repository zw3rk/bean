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

import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Which <b>Ouroboros Leios prototype generation</b> this node speaks. ONE bean binary must serve
 * both the currently deployed {@code prototype-2026w35} magic-164 network and the {@code
 * prototype-2026w36} respin, so the generation is <em>data</em> — never a compiled constant and
 * never a hand-set operator flag that can drift from the network.
 *
 * <h2>Where the value comes from: the network's own genesis</h2>
 *
 * <p>{@code dijkstra-genesis.json} is part of the pinned config set the supervisor fetches from the
 * authoring repository, so it <em>is</em> the network's configuration and cannot disagree with it.
 * Its content changed shape between the two generations:
 *
 * <ul>
 *   <li><b>w35</b> — four ref-script parameters only ({@code maxRefScriptSizePerBlock}, {@code
 *       maxRefScriptSizePerTx}, {@code refScriptCostMultiplier}, {@code refScriptCostStride}).
 *   <li><b>w36</b> — the same four plus {@code minPoolMargin}, {@code plutusV4CostModel} and the
 *       <b>nine required Leios parameters</b>, of which {@code leiosCommitteeSize} is the sentinel
 *       this class keys on (cardano-ledger {@code 1587f21a7d1306dc590c2749a5c66232ef66aad0}, {@code
 *       eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:361-379} — the {@code FromJSON
 *       (UpgradeDijkstraPParams Identity era)} instance parses it with {@code .:}, i.e. REQUIRED,
 *       so a w36 genesis always has it and a w35 genesis never does).
 *   <li><b>w41</b> — the w36 document plus <b>eight more required parameters</b> ({@code
 *       perasMinCandidateBlockAge}, {@code perasHealingFactor}, {@code perasCertBoost}, {@code
 *       perasTargetCommitteeSize}, {@code perasBootstrapRound}, {@code
 *       perasQuorumThresholdSafetyMargin}, {@code refInputsCostPerMultiAssetPolicy}, {@code
 *       refInputsCostPerDatumByte}): cardano-ledger {@code
 *       505fa72260632fca6df33e18e18719730bf9a460}, {@code PParams.hs:442-468}, all {@code .:}. The
 *       live w40a line ({@code d93c6546}, {@code :361-379}) has none of them, so their presence as
 *       a group is the only clean w41 marker (the handshake, header bytes and block body are the
 *       same; {@code reports/leios-w41-delta.md} §6.1).
 * </ul>
 *
 * <h2>Where the generation is (and is NOT) consulted</h2>
 *
 * <p>Where the wire is self-describing the decoders discriminate on the <b>bytes they actually
 * read</b> and treat this generation only as a cross-check — a {@code block_body} of arity 3 is
 * unambiguously w36 and one of arity 4 unambiguously w35, so those paths branch on the arity and
 * refuse (never guess) on a shape that matches neither. This switch is for the places the wire
 * gives no signal at all: the committee cutoff rule, the BLS proof-of-possession domain-separation
 * tag, the top-level admissibility of transaction-body keys 24/27, and the {@code
 * account_balance_intervals} key/interval grammar.
 *
 * <h2>Lifecycle</h2>
 *
 * <p>The boot sequence resolves the generation once — an explicit {@code
 * -Dcardano.bean.leios.prototype} override if the operator set one, else the genesis-derived value
 * — and {@linkplain #arm(LeiosPrototype) arms} it before any Leios path runs. Re-arming to a
 * DIFFERENT generation throws: a node cannot change which network it is on mid-flight, and silently
 * accepting the second value would leave the already-built committee/decoders disagreeing with the
 * rest of the process.
 *
 * <h2>Comparing generations</h2>
 *
 * <p>The constants are declared in release order, and that order is load-bearing: a rule that a
 * generation introduced and its successors kept is tested with {@link #atLeast(LeiosPrototype)}
 * ({@code atLeast(W36)}), never with {@code == W36}. An equality test reads every LATER generation
 * as the oldest one — the trap the rc-2026w41 delta names first ({@code reports/leios-w41-delta.md}
 * §6.3). A later generation whose own revision changes such a rule changes that site when it is
 * implemented; the delta lists the rules each generation changed.
 *
 * <p>{@link #NONE} is declared first and is not a generation. A mainnet, preview or preprod node
 * without {@code --leios} answers it from {@link #active()}, so {@code atLeast(W36)} and {@code
 * atLeast(W42)} stay false. It is never a stand-in for {@link #W36}.
 */
public enum LeiosPrototype {

  /**
   * No Leios generation. The answer {@link #active()} gives when the boot sequence has not armed
   * one: a public network without {@code --leios}, and any tool that never arms. Ordered below
   * every prototype, so {@code NONE.atLeast(W36)} and {@code NONE.atLeast(W42)} are false. Conway
   * rules (exact-drain withdrawals, the pre-w41 apply-tx envelope) are the {@code !atLeast(W36)} /
   * {@code !atLeast(W41)} arms, which this state takes.
   */
  NONE,

  /**
   * {@code prototype-2026w35} — the four-ref-script Leios document. 4-element {@code block_body}
   * with a leading {@code invalid_transactions} set, 99 %-stake-coverage committee cutoff,
   * proof-of-possession under the <em>signing</em> ciphersuite DST, no top-level {@code
   * required_top_level_guards} / {@code starting_account_balance_intervals}, {@code
   * account_balance_intervals} keyed by {@code credential}. Not the public-network fallback: that
   * is {@link #NONE}.
   */
  W35,

  /**
   * {@code prototype-2026w36} — the respin generation. 3-element {@code block_body} with the {@code
   * is_valid} flag moved to a fourth element of each {@code block_transaction}, top-N-by-count
   * committee cutoff, proof-of-possession under the dedicated {@code BLS_POP_…} DST, top-level
   * transaction-body keys 24 and 27 admissible, {@code account_balance_intervals} keyed by {@code
   * reward_account} with a third bare-{@code coin} interval arm.
   */
  W36,

  /**
   * {@code rc-2026w41} — the next generation of the respin line (cardano-ledger {@code 505fa722},
   * ouroboros-consensus {@code 5cc95f4c}). Same block body, transactions, committee rule ({@code
   * seatedLeiosCandidates}, {@code LeiosCommittee.hs} identical to {@code d93c6546}) and BLS tags
   * as w36; it changes the Leios mini-protocol tags and limits, the header checks, eight new
   * protocol parameters and several ledger rules ({@code reports/leios-w41-delta.md} §2-5).
   *
   * <p><b>Recognised, not yet supported.</b> {@link #arm(LeiosPrototype)} refuses it, so a node
   * whose override names w41 stops at boot instead of running the w36 wire against a w41 network.
   * The refusal goes when the w41 rules are implemented (the delta's batch 9). A 24-key genesis is
   * {@link #W42}, not this constant.
   */
  W41,

  /**
   * The 24-key Leios document: the w36 shape plus the eight rc-2026w41 parameters ({@code peras*}
   * and {@code refInputsCost*}). {@link #forDijkstraGenesis(boolean, boolean)} returns it when both
   * groups are present.
   *
   * <p><b>Recognised, not yet supported.</b> {@link #arm(LeiosPrototype)} refuses it, so a 24-key
   * boot stops here and does not run w36 or w41 rules. Ordered after {@link #W41}, so {@code
   * atLeast(W42)} is false for {@link #NONE}, {@link #W35}, {@link #W36} and {@link #W41}.
   */
  W42;

  /**
   * The generations {@link #arm(LeiosPrototype)} refuses: recognised (a genesis or override naming
   * one is read correctly) but not implemented. Emptied as each is implemented.
   */
  private static final java.util.Set<LeiosPrototype> RECOGNISED_NOT_SUPPORTED =
      java.util.EnumSet.of(W41, W42);

  /**
   * Whether this generation is {@code other} or a later one: {@code W36.atLeast(W36)} and every
   * later respin generation hold, {@code W35.atLeast(W36)} and {@code NONE.atLeast(W36)} do not,
   * and {@code NONE.atLeast(W42)} does not. The comparison follows the declaration order (see the
   * class doc).
   */
  public boolean atLeast(LeiosPrototype other) {
    return compareTo(java.util.Objects.requireNonNull(other, "other")) >= 0;
  }

  /**
   * The operator override. {@code w35} / {@code w36} / {@code w41}; unset (the normal case) lets
   * the genesis decide. Anything else is a hard error rather than a silent fallback — a typo here
   * decides which wire bean speaks, and the failure would otherwise show up as an unexplained chain
   * stall.
   */
  public static final String PROPERTY = "cardano.bean.leios.prototype";

  /** The generation the boot sequence armed, or {@code null} while nothing has been armed. */
  private static final AtomicReference<LeiosPrototype> ARMED = new AtomicReference<>();

  /**
   * The generation this process speaks: the {@linkplain #arm(LeiosPrototype) armed} value if the
   * boot sequence has run, else the {@link #PROPERTY} override, else {@link #NONE}. A node without
   * {@code --leios} does not arm, so readers see {@link #NONE} and both {@code atLeast(W36)} and
   * {@code atLeast(W42)} are false. {@link #W35} is not this fallback.
   */
  public static LeiosPrototype active() {
    LeiosPrototype armed = ARMED.get();
    if (armed != null) {
      return armed;
    }
    LeiosPrototype override = resolveOverride(System.getProperty(PROPERTY)).orElse(NONE);
    refuseIfNotSupported(override);
    return override;
  }

  /**
   * Arm the generation for this process. Idempotent for the same value; a conflicting re-arm throws
   * rather than silently re-pointing a running node at a different wire. A generation this build
   * recognises but does not implement ({@link #W41}, {@link #W42}) is refused before anything is
   * armed.
   */
  public static void arm(LeiosPrototype prototype) {
    if (prototype == null) {
      throw new IllegalArgumentException("the Leios prototype generation must not be null");
    }
    refuseIfNotSupported(prototype);
    LeiosPrototype previous = ARMED.compareAndExchange(null, prototype);
    if (previous != null && previous != prototype) {
      throw new IllegalStateException(
          "the Leios prototype generation is already armed as "
              + previous
              + " and cannot be re-armed as "
              + prototype
              + " — one process speaks one wire generation");
    }
  }

  /** The refusal shared by {@link #arm} and the unarmed {@link #active()} override branch. */
  private static void refuseIfNotSupported(LeiosPrototype prototype) {
    if (RECOGNISED_NOT_SUPPORTED.contains(prototype)) {
      throw new IllegalStateException(
          "the Leios prototype generation "
              + prototype
              + " is recognised, not yet supported by this build: its Leios"
              + " mini-protocol tags, header checks, protocol parameters and ledger rules are not"
              + " implemented, and running an earlier generation's rules on that network would"
              + " fork off it. Refusing to start");
    }
  }

  /**
   * Drop the armed generation. <b>Tests only</b>: production arms exactly once, at boot. Kept
   * public because the dual-mode tests live in ledger-dijkstra, consensus and node-app, none of
   * which share a package with this class.
   */
  public static void resetForTesting() {
    ARMED.set(null);
  }

  /**
   * The generation a {@code dijkstra-genesis.json} declares: {@code leiosCommitteeSize} present ⇒
   * {@link #W36}, absent ⇒ {@link #W35}. See the class doc for why that key is the sentinel.
   */
  public static LeiosPrototype forDijkstraGenesis(boolean hasLeiosCommitteeSize) {
    return forDijkstraGenesis(hasLeiosCommitteeSize, false);
  }

  /**
   * The generation a {@code dijkstra-genesis.json} declares, given whether it carries the nine
   * Leios parameters and whether it carries the eight w41 parameters: neither ⇒ {@link #W35} (the
   * four-ref-script document, not {@link #NONE}), the nine alone ⇒ {@link #W36}, both ⇒ {@link
   * #W42}. The eight without the nine is no generation's document and throws. A 15-key synthetic
   * w36 file has the nine and not the eight, so it stays {@link #W36}; {@code maxPledgeLeverage} is
   * not a sentinel.
   */
  public static LeiosPrototype forDijkstraGenesis(
      boolean hasLeiosCommitteeSize, boolean hasW41Parameters) {
    if (hasW41Parameters && !hasLeiosCommitteeSize) {
      throw new IllegalArgumentException(
          "a dijkstra-genesis with the rc-2026w41 parameters but without the Leios parameters"
              + " declares no generation: rc-2026w41 requires both");
    }
    return hasW41Parameters ? W42 : hasLeiosCommitteeSize ? W36 : W35;
  }

  /**
   * Parse a {@link #PROPERTY} value: {@code null}/blank ⇒ no override; {@code w35}/{@code
   * w36}/{@code w41} (any case, surrounding blanks ignored) ⇒ that generation; anything else
   * throws. A {@code w41} override is read, and then refused by {@link #arm(LeiosPrototype)} like a
   * w41 genesis.
   */
  public static Optional<LeiosPrototype> resolveOverride(String value) {
    if (value == null || value.isBlank()) {
      return Optional.empty();
    }
    return switch (value.trim().toLowerCase(Locale.ROOT)) {
      case "w35", "2026w35", "prototype-2026w35" -> Optional.of(W35);
      case "w36", "2026w36", "prototype-2026w36" -> Optional.of(W36);
      case "w41", "2026w41", "rc-2026w41" -> Optional.of(W41);
      default ->
          throw new IllegalArgumentException(
              "-D"
                  + PROPERTY
                  + " must be \"w35\" (the deployed magic-164 generation), \"w36\" (the respin)"
                  + " or \"w41\" (rc-2026w41), but was \""
                  + value
                  + "\"");
    };
  }
}
