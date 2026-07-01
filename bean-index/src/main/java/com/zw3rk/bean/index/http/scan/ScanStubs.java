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
package com.zw3rk.bean.index.http.scan;

import com.zw3rk.bean.index.http.Json;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The single, honest registry of cardanoscan.io response fields the bean-index substrate does not
 * yet derive — the "full shape, stubbed" contract of the cardanoscan-compat surface. Every field
 * listed here is emitted by the reshapers as JSON {@code null} (never omitted, so a client's schema
 * is stable), and its {@code reason} says why and what would fill it. Two kinds:
 *
 * <ul>
 *   <li><b>Ledger-epoch/reward state</b> the indexer deliberately drops (ADR-0011) — pool
 *       live/active stake &amp; saturation &amp; lifetime blocks/rewards, reward-account balances,
 *       network reserves/treasury, epoch aggregates, governance voting power. Filled by persisting
 *       epoch snapshots or bridging Ogmios {@code queryLedgerState}.
 *   <li><b>Fields reachable with more decode/deps we chose not to pull</b> — the deep Praos header
 *       crypto (vrf vkey, operational-cert hot-vkey/kes-period/sigma, kes signature, leader/nonce
 *       VRF split) lives on {@code consensus.PraosHeader}, which bean-index does not depend on (it
 *       drags crypto-ffi-sodium native libs into the read-only indexer); {@code scriptDataHash} is
 *       not modelled on {@code Transaction}; block {@code timestamp} needs the network genesis
 *       system-start + slot-length.
 * </ul>
 *
 * <p>The reshapers reference {@link #nul(Json.Obj, String)} so the stub sites are greppable, and
 * {@link #notesJson()} exposes the whole registry at {@code /api/v1/_meta/stubs} for auditability
 * (and drives the cardanoscan-parity test's "stubbed ⇒ null" assertions).
 */
public final class ScanStubs {

  private ScanStubs() {}

  /** Reasons, grouped by the resource whose cardanoscan shape carries the stubbed field. */
  private static final Map<String, String> REASONS = new LinkedHashMap<>();

  static {
    // Block — deep Praos header crypto (needs consensus.PraosHeader; bean-index avoids that dep).
    REASONS.put(
        "block.vrfVKey",
        "needs consensus.PraosHeader decode (bean-index avoids the consensus/native dep)");
    REASONS.put(
        "block.leaderVrf",
        "Praos derives leader value from the single vrf output; the cardanoscan {natural,cert}"
            + " split needs the full header");
    REASONS.put(
        "block.nonceVrf",
        "Praos derives the nonce contribution from the single vrf output; needs the full header");
    REASONS.put(
        "block.operationalCert.hotVKey",
        "needs consensus.PraosHeader (BlockHeader exposes only the opcert counter)");
    REASONS.put("block.operationalCert.kesPeriod", "needs consensus.PraosHeader");
    REASONS.put("block.operationalCert.sigma", "needs consensus.PraosHeader");
    REASONS.put(
        "block.timestamp",
        "needs network genesis system-start + slot-length (not wired into bean-index)");
    // Transaction — one field not modelled on the decoded Transaction record.
    REASONS.put(
        "transaction.scriptDataHash",
        "not modelled on the decoded Transaction; would require re-parsing the body CBOR");
    REASONS.put("transaction.timestamp", "needs network genesis system-start + slot-length");
    REASONS.put(
        "transaction.metadata",
        "the aux-data is indexed by slot; the per-tx metadata projection is a later pass");
    // Asset — on-chain CIP-25/68 + off-chain CIP-26 metadata enrichment.
    REASONS.put(
        "asset.metadata",
        "CIP-25/68 on-chain + CIP-26 registry (ticker/decimals) enrichment is a later pass");
    // Pool stats / reward account / network state / epoch — the ledger-epoch/reward state
    // (ADR-0011).
    REASONS.put("pool.liveStake", "needs ledger epoch stake distribution (not indexed)");
    REASONS.put("pool.activePledge", "needs ledger epoch stake state");
    REASONS.put("pool.saturationLevel", "needs ledger epoch stake distribution + total-stake");
    REASONS.put("pool.lifetimeBlocks", "needs per-epoch block-production history");
    REASONS.put(
        "pool.currentEpochBlocks", "needs per-block issuer tracking (the reward-update pass)");
    REASONS.put("pool.lifetimeRewards", "needs ledger reward state");
    REASONS.put("pool.activeStake", "the ledger-accounting projection is not wired on this index");
    REASONS.put("rewardAccount.stake", "needs ledger epoch stake state");
    REASONS.put("rewardAccount.rewardsAvailable", "needs ledger reward state");
    // The per-epoch reward *earned* history is now real (/api/v1/rewardAccount/history, backed by
    // LedgerAccountingHistory); only the amounts *withdrawn* stay stubbed (no withdrawal index).
    REASONS.put(
        "rewardAccount.rewardsWithdrawn",
        "amounts withdrawn are not tracked (no withdrawal index); reward-earned history is served"
            + " at /api/v1/rewardAccount/history");
    REASONS.put("network.circulatingSupply", "needs ada-pots / epoch-boundary ledger state");
    REASONS.put("network.reserves", "needs ada-pots");
    REASONS.put("network.treasury", "needs ada-pots");
    // Per settled epoch, activeStake/poolCount/blockCount/fees/rewards are now retained
    // (LedgerAccountingHistory); only these two per-epoch fields remain deferred.
    REASONS.put(
        "epoch.aggregates",
        "settled-epoch activeStake/poolCount/blockCount/fees/rewards are retained per epoch"
            + " (LedgerAccountingHistory); txCount + start/end time remain deferred");
    REASONS.put("epoch.txCount", "needs per-epoch transaction-count aggregation");
    REASONS.put(
        "epoch.startTime",
        "needs the network genesis system-start + slot-length (not wired into bean-index)");
    REASONS.put("epoch.endTime", "needs the network genesis system-start + slot-length");
    REASONS.put(
        "governance.votingPower",
        "raw vote counts are indexed; stake-weighted voting power needs ledger state");
    REASONS.put("governance.committeeState", "committee membership/threshold needs ledger state");
  }

  /** The reason a given stub key is null, or a generic note when the key is not pre-registered. */
  public static String reason(String key) {
    return REASONS.getOrDefault(key, "not derivable from the current bean-index substrate");
  }

  /**
   * Emit {@code field} as JSON {@code null} on {@code o} — the single stub site so every
   * intentionally-absent cardanoscan field is greppable and consistent. {@code key} is the registry
   * key (e.g. {@code "block.vrfVKey"}); it is not written, only used to keep the reason
   * discoverable.
   */
  public static Json.Obj nul(Json.Obj o, String field) {
    return o.nul(field);
  }

  /**
   * The whole stub registry as JSON ({@code {"<key>":"<reason>", …}}) for {@code
   * /api/v1/_meta/stubs}.
   */
  public static String notesJson() {
    Json.Obj o = Json.obj();
    REASONS.forEach(o::str);
    return o.build();
  }
}
