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
 *       live/active stake &amp; saturation &amp; lifetime <em>rewards</em>, reward-account
 *       balances, network reserves/treasury, governance voting power. Filled by persisting epoch
 *       snapshots or bridging Ogmios {@code queryLedgerState}. (Pool lifetime/current-epoch
 *       <em>blocks</em> and the settled-epoch aggregates — incl. txCount and, when a genesis
 *       wall-clock is wired, start/end time — are now served from the ledger-accounting projection
 *       + history.)
 *   <li><b>Fields reachable with more decode/deps we chose not to pull</b> — {@code scriptDataHash}
 *       is not modelled on {@code Transaction}; block {@code timestamp} needs the network genesis
 *       system-start + slot-length. (The deep Praos header crypto — vrf vkey, operational-cert
 *       hot-vkey/kes-period/sigma, leader/nonce VRF split — is <em>no longer</em> stubbed: {@code
 *       ScanBlockApi} now decodes it via {@code consensus.PraosHeader}, since bean-index gained the
 *       downward {@code consensus} edge without a native dep, per ADR-0033's revisit trigger.)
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
    // Block — the deep Praos header crypto (vrfVKey, operationalCert hotVKey/kesPeriod/sigma, the
    // leaderVrf/nonceVrf split) is now SERVED: ScanBlockApi decodes it from the raw Conway header
    // via consensus.PraosHeader (bean-index gained the downward consensus edge — ADR-0033's revisit
    // trigger). Only the wall-clock timestamp stays stubbed here (needs the genesis system-start).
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
    // pool.lifetimeBlocks + pool.currentEpochBlocks are now served from the ledger-accounting
    // projection when it is wired (task #22 — the monotone lifetime accumulator + nesBcur); null
    // only when no accounting is wired. Lifetime *rewards* stay stubbed: the reward Result is
    // per-credential, so a per-pool total is not cleanly attributable from it.
    REASONS.put(
        "pool.lifetimeRewards",
        "the reward Result is per-credential (delegators + operator), not attributable per pool");
    REASONS.put("pool.activeStake", "the ledger-accounting projection is not wired on this index");
    REASONS.put(
        "rewardAccount.status",
        "stake-key registration is not tracked by LedgerProjection; only delegation/rewards/UTxO"
            + " presence is known, which is not the same as registration");
    REASONS.put("rewardAccount.stake", "needs ledger epoch stake state");
    REASONS.put("rewardAccount.rewardsAvailable", "needs ledger reward state");
    // The per-epoch reward *earned* history is real (/api/v1/rewardAccount/history, backed by
    // LedgerAccountingHistory); the cumulative amount *withdrawn* is served from the
    // WithdrawalTracker (a rollback-aware fold of tx_body withdrawals) when wired, else null. The
    // tracker folds the post-bootstrap tail, so on a snapshot-bootstrapped index it counts only
    // post-snapshot withdrawals; a from-genesis fold counts them all.
    REASONS.put(
        "rewardAccount.rewardsWithdrawn",
        "the cumulative lovelace withdrawn is served from the WithdrawalTracker (a rollback-aware"
            + " fold of tx_body withdrawals) when wired, else null; reward-earned history is served"
            + " at /api/v1/rewardAccount/history");
    REASONS.put("network.circulatingSupply", "needs ada-pots / epoch-boundary ledger state");
    REASONS.put("network.reserves", "needs ada-pots");
    REASONS.put("network.treasury", "needs ada-pots");
    // Network protocol parameters (task #57) — served from the bootstrap-snapshot ProtocolParams
    // (SnapshotLoader.loadProtocolParams) when the ledger-accounting projection is snapshot-seeded
    // on this index; the whole block is null otherwise (a from-genesis / checkpoint-restored serve
    // path carries no decoded pparams). The value is as-of the bootstrap snapshot — a
    // post-bootstrap
    // ParameterChange is not re-decoded (rare).
    REASONS.put(
        "network.protocolParams",
        "served from the bootstrap-snapshot ProtocolParams when the ledger-accounting projection is"
            + " snapshot-seeded on this index; null (whole block) otherwise (a from-genesis /"
            + " checkpoint-restored serve path carries no decoded pparams)");
    // Execution-unit prices are the sole cardanoscan protocolParams field with no bean source: the
    // Conway PParams decoder skips idx 16 (prices), so they are absent from ProtocolParams and stay
    // null even when the rest are served.
    REASONS.put(
        "network.protocolParams.priceMem",
        "execution-unit prices are not decoded into bean's ProtocolParams (skipped at Conway"
            + " pparams idx 16); always null even when the other pparams are served");
    REASONS.put(
        "network.protocolParams.priceSteps",
        "execution-unit prices are not decoded into bean's ProtocolParams (skipped at Conway"
            + " pparams idx 16); always null even when the other pparams are served");
    // Per settled epoch, activeStake/poolCount/blockCount/txCount/fees/rewards are now retained
    // (LedgerAccountingHistory); start/end time are served when a genesis wall-clock is wired.
    REASONS.put(
        "epoch.aggregates",
        "settled-epoch activeStake/poolCount/blockCount/txCount/fees/rewards are retained per epoch"
            + " (LedgerAccountingHistory); start/end time need the genesis system-start");
    // epoch.startTime/endTime are served (all epochs) when a genesis-derived EpochTime is installed
    // on the accounting projection (task #21, uniform-slot networks); null otherwise.
    REASONS.put(
        "epoch.startTime",
        "served when the genesis system-start + slot-length is wired (uniform-slot networks); null"
            + " otherwise (e.g. no genesis, or mainnet's Byron-prefix slot-length change)");
    REASONS.put(
        "epoch.endTime",
        "served when the genesis system-start + slot-length is wired; null otherwise");
    // A DRep's stake-weighted voting power on /drep/:x IS served (Σ set-snapshot active stake of
    // the
    // credentials vote-delegated to it, via GovernanceStateTracker + the accounting stake snapshot)
    // when both are wired+seeded; it falls back to null otherwise. What stays stubbed: the
    // per-action stake-weighted tally (SPO + committee weighting), which needs the pool stake +
    // committee state below.
    REASONS.put(
        "governance.votingPower",
        "DRep voting power on /drep/:x is served from the vote-delegation graph weighted by the"
            + " ledger set-snapshot stake when the accounting projection is seeded (else null); the"
            + " per-action SPO/committee-weighted tally stays out of the accounting scope");
    // The vote-delegation graph is tracked, but the current committee is enactment (ratification)
    // state — only PROPOSED update_committee actions are indexed, not the enacted membership.
    REASONS.put(
        "governance.committeeState",
        "current constitutional-committee members + term epochs + threshold need update-committee"
            + " enactment (ratification) state; bean-index indexes proposed update-committee"
            + " actions but not the enacted committee — ratification is out of the accounting scope"
            + " (ADR-0033)");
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
