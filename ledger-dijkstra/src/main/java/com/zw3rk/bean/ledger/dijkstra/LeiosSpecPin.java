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
package com.zw3rk.bean.ledger.dijkstra;

/**
 * The <b>single provenance pin</b> for "what Leios/Dijkstra spec is bean authoritative against?" —
 * one grep ({@code LeiosSpecPin}) answers it (M9.2 P0, {@code
 * lode/plan/m9.2-authoritative-leios-eb-validation.md} §3.3). It composes the two independently
 * moving upstream surfaces into one auditable value:
 *
 * <ul>
 *   <li><b>ledger</b> (tx-level grammar): {@link #LEDGER_COMMIT} / {@link #CDDL_SHA256}, sourced
 *       verbatim from {@link PinnedCddl} — so the ledger seam has exactly one source of truth (this
 *       class never restates the sha, it re-exports it);
 *   <li><b>consensus / wire</b> (header, block body, vote, cert): {@link #CONSENSUS_WIRE_COMMIT},
 *       the {@code ouroboros-consensus} {@code leios-prototype} revision the deployed Musashi net
 *       speaks ({@code lode/research/leios/respin-wire-2026-07.md}). The {@code consensus} module
 *       cannot depend on {@code ledger-dijkstra} (the {@code LeiosEbApplicator} seam is deliberately
 *       generic over {@code S}), so it carries a byte-for-byte <b>mirror</b>
 *       ({@code com.zw3rk.bean.consensus.leios.LeiosSpecPin}); {@code LeiosSpecPinConsistencyTest}
 *       (node-app, which sees both) asserts the mirror never drifts from this canonical pin.
 * </ul>
 *
 * <h2>Era dispatch note (ADR-0012)</h2>
 *
 * bean is authoritative for Leios EB validation only in the <b>Dijkstra</b> era. This class carries
 * that era's wire identity as plain constants ({@link #ERA_NAME} / {@link #ERA_TELESCOPE_INDEX} /
 * {@link #ERA_BLOCK_ARM} / {@link #ERA_PROTOCOL_MAJOR}) — the same identity the era-agnostic
 * registry {@code com.zw3rk.bean.network.protocols.era.Era#DIJKSTRA} publishes (ADR-0012),
 * restated here because {@code ledger-dijkstra} does not depend on {@code network-protocols}. The
 * follow/apply seam dispatches "validate this EB with the Dijkstra phase-1 validator" by era tag via
 * {@link #authoritativeForBlockArm(int)} / {@link #authoritativeForProtocolMajor(int)}, so a
 * non-Dijkstra block is never routed through the Dijkstra validator.
 */
public final class LeiosSpecPin {

  private LeiosSpecPin() {}

  /**
   * The pinned {@code input-output-hk/cardano-ledger} commit — the tx-level grammar bean's Dijkstra
   * phase-1 validator is authoritative against. Re-exported from {@link PinnedCddl#COMMIT} so the
   * ledger pin has a single source of truth.
   */
  public static final String LEDGER_COMMIT = PinnedCddl.COMMIT;

  /** The pinned Dijkstra CDDL sha-256 (re-exported from {@link PinnedCddl#CDDL_SHA256}). */
  public static final String CDDL_SHA256 = PinnedCddl.CDDL_SHA256;

  /**
   * The pinned {@code IntersectMBO/ouroboros-consensus} {@code leios-prototype} commit — the header /
   * block-body / vote / certificate wire the deployed Musashi (magic-164) net speaks
   * ({@code prototype-2026w28}; {@code lode/research/leios/respin-wire-2026-07.md} source pins). This
   * is the faster-moving of the two surfaces; the {@code consensus} module chases it.
   */
  public static final String CONSENSUS_WIRE_COMMIT = "e013c2003613af1bf675350572fa0b6752ae56ea";

  /** The network this pin is authoritative for: the Musashi Leios testnet (network magic 164). */
  public static final long NETWORK_MAGIC = 164L;

  /**
   * Human label of the network these pins describe. Not authoritative-for-mainnet: the Dijkstra CDDL
   * is not yet frozen, so this is best-effort-for-Musashi (M9.2 §11).
   */
  public static final String NETWORK_NAME = "Musashi (Leios prototype testnet)";

  // ---- Era identity (ADR-0012) — the tag the follow/apply seam dispatches on -----------------

  /** The era bean is authoritative for Leios EB validation in. */
  public static final String ERA_NAME = "Dijkstra";

  /** Dijkstra's 0-based position in the HFC {@code ns8} telescope (the ChainSync/N2C era tag). */
  public static final int ERA_TELESCOPE_INDEX = 7;

  /** Dijkstra's arm in the BlockFetch {@code cardanoBlock} union (Conway 7, Dijkstra 8). */
  public static final int ERA_BLOCK_ARM = 8;

  /** Dijkstra's protocol major version (pv-12). */
  public static final int ERA_PROTOCOL_MAJOR = 12;

  /**
   * Whether a block on the given {@code cardanoBlock} union arm is the Dijkstra era this pin governs
   * — the era-tag dispatch the follow/apply seam uses to route (only) a Dijkstra block through the
   * Dijkstra EB validator.
   */
  public static boolean authoritativeForBlockArm(int blockArm) {
    return blockArm == ERA_BLOCK_ARM;
  }

  /** As {@link #authoritativeForBlockArm(int)} but keyed on the enacted protocol major version. */
  public static boolean authoritativeForProtocolMajor(int protocolMajor) {
    return protocolMajor == ERA_PROTOCOL_MAJOR;
  }
}
