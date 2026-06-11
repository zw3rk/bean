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
 * (M7.0, the era-agnostic foundation; see {@code lode/plan/dijkstra-hardfork.md} + {@link
 * ../decisions ADR-0012}).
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
 * <p>{@link #codecsImplemented} is {@code true} only for eras whose block/tx/pparams codecs and
 * validation this node actually implements. Conway is fully implemented; Dijkstra is <b>recognised
 * but not yet decodable</b> — its byte codecs are deliberately deferred until the Dijkstra ledger
 * CDDL freezes (plan §7). Decode sites use this to <em>name</em> Dijkstra and fail/skip explicitly,
 * rather than treating it as an unknown era index.
 */
public enum Era {

  /** Conway — the current mainnet era; fully implemented. */
  CONWAY("Conway", 6, 7, 9, 11, true),

  /**
   * Dijkstra — the next era (protocol major 12). Wire identity is known and frozen; block/tx codecs
   * are pending the ledger CDDL freeze, so {@link #codecsImplemented} is {@code false}.
   */
  DIJKSTRA("Dijkstra", 7, 8, 12, 12, false);

  private final String displayName;
  private final int telescopeIndex;
  private final int blockArm;
  private final int protocolMajorLow;
  private final int protocolMajorHigh;
  private final boolean codecsImplemented;

  Era(
      String displayName,
      int telescopeIndex,
      int blockArm,
      int protocolMajorLow,
      int protocolMajorHigh,
      boolean codecsImplemented) {
    this.displayName = displayName;
    this.telescopeIndex = telescopeIndex;
    this.blockArm = blockArm;
    this.protocolMajorLow = protocolMajorLow;
    this.protocolMajorHigh = protocolMajorHigh;
    this.codecsImplemented = codecsImplemented;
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

  /** Whether this node implements this era's codecs + validation (Conway yes; Dijkstra not yet). */
  public boolean codecsImplemented() {
    return codecsImplemented;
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
