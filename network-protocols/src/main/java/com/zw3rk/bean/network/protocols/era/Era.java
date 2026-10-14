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
package com.zw3rk.bean.network.protocols.era;

import java.util.Optional;

/**
 * A Cardano ledger era as it appears on the Hard Fork Combinator wire, and whether this node can
 * yet decode/validate it. This is the single source of truth for "which eras exist" and their wire
 * identity — replacing the scattered {@code CONWAY_ERA = 6}/{@code CONWAY_BLOCK = 7} constants
 * (M7.0, the era-agnostic foundation; see {@code lode/plan/dijkstra-hardfork.md} and {@code
 * lode/decisions/0012-era-agnostic-architecture.md}).
 *
 * <p>Two distinct indices, both confirmed against upstream master (the local checkouts are stale):
 *
 * <ul>
 *   <li><b>telescope index</b> — the era's 0-based position in the HFC {@code ns8} telescope. It is
 *       what the ChainSync header ({@code ns8}), the BlockFetch/TxSubmission2 tx ({@code ns8}), and
 *       the N2C envelopes (GenTx, LocalStateQuery {@code GetCurrentEra}/QueryIfCurrent) all carry
 *       as the era tag.
 *   <li><b>block arm</b> — the era's arm in the BlockFetch {@code cardanoBlock} union. It is the
 *       telescope index <i>+ 1</i> for every Shelley-based era, because Byron occupies arm 0 with
 *       no arm 1 (so Conway = arm 7, Dijkstra = arm 8). Stored explicitly rather than derived, to
 *       keep the Byron special case out of the arithmetic.
 * </ul>
 *
 * <p>Sources (upstream, fetched 2026-06-11): {@code ouroboros-consensus} {@code Cardano/Block.hs}
 * (Conway = {@code CardanoEras} index 6, Dijkstra index 7) and {@code cddl/node-to-node/*} ({@code
 * [8, dijkstra.block]}); {@code cardano-ledger} {@code cardano-ledger-core/.../Definition/Era.hs}
 * ({@code DijkstraEra ProtVerLow=ProtVerHigh=12}, {@code ConwayEra} 9..11).
 *
 * <p>This enum is the one source of truth for era identity (A-ERA). The consensus {@code
 * HeaderFacts.Era} and {@code ConsensusHeaderProjection.Era} are JDK-only projections of it by
 * name, and ledger modules that may not depend on this module restate its protocol-major windows;
 * {@code Regression_a_era_single_era_identity} and {@code LedgerAccountingProtocolEraTest} fail
 * when any of those drift, and when a further {@code enum Era} appears.
 *
 * <p><b>Dispatch is by wire tag, never by a capability flag.</b> Decode sites resolve an era with
 * {@link #forBlockArm}/{@link #forTelescopeIndex}; the parsed arms today are Conway and Dijkstra.
 * An unknown protocol major has no era ({@link #forProtocolMajor} is empty) and callers must fail
 * closed on it — never default it to Conway.
 *
 * <p>{@link #codecsImplemented} is a release declaration, <em>not</em> a dispatch input: no
 * production code reads it. It is {@code true} only for an era whose <em>native</em> codec and
 * validation stack is declared complete — Conway. Dijkstra blocks and transactions <b>are</b>
 * decoded and validated today, but through Conway-shaped routes ({@code ConwayShapedBody}, {@code
 * ConwayTx} + {@code asDijkstraShape}); {@code Regression_adversarial_m06_m07_dijkstra_codec_gate}
 * forbids declaring Dijkstra's codecs while those routes remain (M-06/M-07). Pre-Conway eras are
 * decoded by the genesis replay tools but likewise not declared. Never use this flag to decide
 * whether to decode a block.
 */
public enum Era {

  /**
   * Byron — the genesis era (Ouroboros-Classic / Permissive-BFT, protocol major 0–1). Recognised on
   * the wire; block/tx codecs + OBFT consensus are deferred to the genesis-sync plan (M8.8). Byron
   * is the {@code cardanoBlock} arm <b>0</b> with no arm 1 — the one era where {@link #blockArm}
   * equals {@link #telescopeIndex} rather than index + 1.
   */
  BYRON("Byron", 0, 0, 0, 1, false, false),

  /**
   * Shelley — first Praos-family era (TPraos, protocol major 2). Recognised; codecs + TPraos
   * consensus deferred (M8.7).
   */
  SHELLEY("Shelley", 1, 2, 2, 2, false, false),

  /**
   * Allegra — Shelley + timelock scripts (TPraos, protocol major 3). Recognised; deferred (M8.6).
   */
  ALLEGRA("Allegra", 2, 3, 3, 3, false, false),

  /** Mary — Allegra + multi-asset (TPraos, protocol major 4). Recognised; deferred (M8.5). */
  MARY("Mary", 3, 4, 4, 4, false, false),

  /**
   * Alonzo — Mary + Plutus V1 (still TPraos, protocol major 5–6). Recognised; codecs + Plutus V1
   * deferred (M8.4).
   */
  ALONZO("Alonzo", 4, 5, 5, 6, false, false),

  /**
   * Babbage — Alonzo + Plutus V2, and the TPraos→Praos consensus switch (protocol major 7–8).
   * Recognised; codecs + Plutus V2 deferred (M8.3). Its Praos header reuses bean's existing
   * validator.
   */
  BABBAGE("Babbage", 5, 6, 7, 8, false, false),

  /** Conway — the current mainnet era; fully implemented (decode/validate <em>and</em> forge). */
  CONWAY("Conway", 6, 7, 9, 11, true, true),

  /**
   * Dijkstra — the next era (protocol major 12). Wire identity is known and frozen. Its blocks and
   * transactions are decoded through Conway-shaped routes; the <em>native</em> codecs are pending
   * the ledger CDDL freeze and the M-06/M-07 gate, so {@link #codecsImplemented} is {@code false}
   * (a release declaration, not a dispatch input: see the class note). The producer can
   * nevertheless <b>forge</b> the arm-8 Leios ranking block (a Praos header + the four Conway body
   * segments + two {@code StrictMaybe}-null leios/peras cert segments), so {@link
   * #forgeImplemented} is {@code true} — this is what lets the block-producer keep forging across
   * the Conway→Dijkstra hard fork rather than refusing (T1.1/T1.2). Since LF1 it is {@link
   * #forgeable} only in a process that runs the Dijkstra era ({@code --leios}, {@link
   * #enableDijkstra}).
   */
  DIJKSTRA("Dijkstra", 7, 8, 12, 12, false, true);

  /**
   * LF1: whether this process runs the Dijkstra era — the node's {@code --leios} flag (owner ruling
   * 2026-10-14: the flag gates the Dijkstra era and the Leios prototype together). Set once by the
   * node's boot, before any header validator or forge loop is built ({@link #enableDijkstra}). One
   * process-wide value rather than a parameter threaded to each site, because every site that
   * judges the ceiling — the header monitor, each multi-peer header validator, the producer-spine
   * gate, each forge loop — reads it through this registry, so no wiring path can be missed.
   *
   * <p>Default {@code true}: a tool or test that never boots the node keeps today's ceiling (12).
   * The node always sets it from the flag.
   *
   * <p><b>Retire or default it on with the real fork.</b> Off, the ceiling is Conway's 11, as for
   * the stock node without {@code ExperimentalHardForksEnabled} (cardano-node 11.0.1 {@code
   * cardano-node/src/Cardano/Node/Protocol/Cardano.hs:183-185}): a chain that enacts 12 halts the
   * follow with {@code ObsoleteNode}. The release that carries a real Dijkstra hard fork must
   * default this on, or retire the flag, or every node without {@code --leios} stops at the fork.
   */
  private static volatile boolean dijkstraEnabled = true;

  /** LF1: set whether this process runs the Dijkstra era ({@code --leios}); see the field. */
  public static void enableDijkstra(boolean enabled) {
    dijkstraEnabled = enabled;
  }

  /** LF1: whether this process runs the Dijkstra era ({@code --leios}). */
  public static boolean dijkstraEnabled() {
    return dijkstraEnabled;
  }

  private final String displayName;
  private final int telescopeIndex;
  private final int blockArm;
  private final int protocolMajorLow;
  private final int protocolMajorHigh;
  private final boolean codecsImplemented;
  private final boolean forgeImplemented;

  Era(
      String displayName,
      int telescopeIndex,
      int blockArm,
      int protocolMajorLow,
      int protocolMajorHigh,
      boolean codecsImplemented,
      boolean forgeImplemented) {
    this.displayName = displayName;
    this.telescopeIndex = telescopeIndex;
    this.blockArm = blockArm;
    this.protocolMajorLow = protocolMajorLow;
    this.protocolMajorHigh = protocolMajorHigh;
    this.codecsImplemented = codecsImplemented;
    this.forgeImplemented = forgeImplemented;
  }

  /** Human-readable era name (e.g. for log/error messages and the N2C era surface). */
  public String displayName() {
    return displayName;
  }

  /**
   * The era's index in the {@code ns8} HFC telescope — the tag carried by the ChainSync header, the
   * TxSubmission2/BlockFetch tx, and the N2C envelopes (GenTx, LocalStateQuery).
   */
  public int telescopeIndex() {
    return telescopeIndex;
  }

  /** The era's arm in the BlockFetch {@code cardanoBlock} union (Conway 7, Dijkstra 8). */
  public int blockArm() {
    return blockArm;
  }

  /** Lowest protocol major version that activates this era. */
  public int protocolMajorLow() {
    return protocolMajorLow;
  }

  /** Highest protocol major version this era serves (before the next era's hard fork). */
  public int protocolMajorHigh() {
    return protocolMajorHigh;
  }

  /**
   * Whether this era's <em>native</em> codec and validation stack is declared complete (Conway
   * yes; Dijkstra not yet, although its blocks are decoded through Conway-shaped routes). A
   * release declaration only: production code must not read it to decide whether to decode or
   * validate a block ({@code Regression_a_era_single_era_identity} enforces that).
   */
  public boolean codecsImplemented() {
    return codecsImplemented;
  }

  /**
   * Whether the block producer can <b>forge</b> a valid block for this era. This is a separate
   * capability from {@link #codecsImplemented} (decode/validate): bean forges both Conway (arm 7)
   * and the Dijkstra arm-8 Leios ranking block, while full Dijkstra <em>decode</em> awaits the CDDL
   * freeze. The producer-spine hard-fork refuse gate uses this (via {@link
   * #highestForgeableProtocolMajor}) to keep forging across the Conway→Dijkstra fork instead of
   * treating a Dijkstra major as "bean too old".
   */
  public boolean forgeImplemented() {
    return forgeImplemented;
  }

  /**
   * LF1: whether the producer may forge this era in this process — {@link #forgeImplemented} and,
   * for Dijkstra, a process that runs the Dijkstra era ({@code --leios}, {@link #enableDijkstra}).
   * The forge's era gate reads this, so a forge at major 12 without the flag refuses as {@code
   * ERA_NOT_FORGEABLE}.
   */
  public boolean forgeable() {
    return forgeImplemented && (this != DIJKSTRA || dijkstraEnabled);
  }

  /**
   * The highest protocol major any {@linkplain #forgeable forgeable} era serves — the
   * producer-spine refuse ceiling and the header side's {@code ObsoleteNode} ceiling. Derived from
   * the registry, so it tracks new forgeable eras automatically: Dijkstra's {@link
   * #protocolMajorHigh} (12) in a process that runs the Dijkstra era, else Conway's (11), as the
   * stock node's {@code cardanoProtocolVersion} is 12 only under {@code
   * ExperimentalHardForksEnabled} (LF1). An enacted major above this is a genuine "bean too old"
   * condition; at or below it, the era is forgeable.
   */
  public static int highestForgeableProtocolMajor() {
    int max = -1;
    for (Era e : values()) {
      if (e.forgeable() && e.protocolMajorHigh > max) {
        max = e.protocolMajorHigh;
      }
    }
    return max;
  }

  /**
   * LF1: the highest protocol major any {@linkplain #forgeImplemented forge-implemented} era serves
   * — this build's ceiling, the one a process running the Dijkstra era has, whatever {@link
   * #enableDijkstra} says now (12). A constant, so it is safe in a {@code static final}; the
   * ceiling in force is {@link #highestForgeableProtocolMajor}.
   */
  public static int highestImplementedProtocolMajor() {
    int max = -1;
    for (Era e : values()) {
      if (e.forgeImplemented && e.protocolMajorHigh > max) {
        max = e.protocolMajorHigh;
      }
    }
    return max;
  }

  /** The era enacted at the given protocol major version, if any era's window covers it. */
  public static Optional<Era> forProtocolMajor(int protocolMajor) {
    for (Era e : values()) {
      if (protocolMajor >= e.protocolMajorLow && protocolMajor <= e.protocolMajorHigh) {
        return Optional.of(e);
      }
    }
    return Optional.empty();
  }

  /** The era for a ChainSync-header / N2C / tx telescope index, if known. */
  public static Optional<Era> forTelescopeIndex(int telescopeIndex) {
    for (Era e : values()) {
      if (e.telescopeIndex == telescopeIndex) {
        return Optional.of(e);
      }
    }
    return Optional.empty();
  }

  /** The era for a BlockFetch {@code cardanoBlock} union arm, if known. */
  public static Optional<Era> forBlockArm(int blockArm) {
    for (Era e : values()) {
      if (e.blockArm == blockArm) {
        return Optional.of(e);
      }
    }
    return Optional.empty();
  }
}
