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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * The single, honest registry of cardanoscan.io response fields the bean-index substrate does not
 * yet derive — the "full shape, stubbed" contract of the cardanoscan-compat surface. Every field
 * listed here is emitted by the reshapers as JSON {@code null} (never omitted, so a client's schema
 * is stable), and its {@code reason} says why and what would fill it. Two kinds:
 *
 * <ul>
 *   <li><b>Ledger-epoch/reward state</b> — mostly now SERVED from the ledger-accounting projection
 *       when it is wired, and listed here only to document the JSON {@code null} that field carries
 *       when the projection is <em>absent</em> (or, for {@code pool.activeStake}, when the set
 *       snapshot is not yet seeded). Served-when-wired: pool live/active stake, active pledge and
 *       saturation; reward-account stake / rewards-available / registration status; network
 *       reserves / treasury / circulating supply; the settled-epoch aggregates (txCount, and — when
 *       a genesis wall-clock is wired — start/end time); pool lifetime/current-epoch
 *       <em>blocks</em>; DRep voting power. Still genuinely underivable: pool lifetime
 *       <em>rewards</em> (per-pool attribution needs the per-epoch go-snapshot delegation graph,
 *       which the projection does not retain).
 *   <li><b>Fields reachable with more decode/deps we chose not to pull</b> — the block/transaction
 *       {@code timestamp} is now SERVED from the era-aware genesis wall-clock ({@code SlotTime} —
 *       uniform on the testnets, Byron-prefix on mainnet, task&nbsp;#64) when one is wired, and
 *       listed here only to document the JSON {@code null} it carries when no genesis wall-clock is
 *       available. (Transaction {@code scriptDataHash} and {@code metadata} are <em>no longer</em>
 *       stubbed: {@code ScanTxApi} re-parses the script-integrity hash from the body CBOR and
 *       serves the per-tx metadata from {@code TxMetadataProjection}, task #65. The deep Praos
 *       header crypto — vrf vkey, operational-cert hot-vkey/kes-period/sigma, leader/nonce VRF
 *       split — is <em>no longer</em> stubbed: {@code ScanBlockApi} now decodes it via {@code
 *       consensus.PraosHeader}, since bean-index gained the downward {@code consensus} edge without
 *       a native dep, per ADR-0033's revisit trigger.)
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
    // trigger). The wall-clock timestamp is served from the era-aware genesis clock when wired
    // (task
    // #64); the reason here documents the null it carries when no genesis wall-clock is available.
    REASONS.put(
        "block.timestamp",
        "served from the era-aware genesis wall-clock (SlotTime: systemStart + slot·slotLength,"
            + " Byron-prefix on mainnet) when a genesis is wired; null when no genesis wall-clock"
            + " is available (task #64)");
    // Transaction — scriptDataHash and metadata are now SERVED (task #65): scriptDataHash is
    // re-parsed from the body CBOR (tx_body key 11) via ConwayTx.scriptDataHash, and metadata comes
    // from the per-tx TxMetadataProjection. The wall-clock timestamp (the containing block slot's
    // begin-of-slot instant) is served from the same era-aware genesis clock when wired (task #64).
    REASONS.put(
        "transaction.timestamp",
        "served from the era-aware genesis wall-clock (the containing block slot's begin-of-slot"
            + " instant) when a genesis is wired; null when no genesis wall-clock is available"
            + " (task #64)");
    // transaction.metadata is served from the per-tx TxMetadataProjection (a rollback-aware fold of
    // each tx's auxiliary-data label map) when wired; null (partial) when the projection is not
    // wired on this index or the transaction carries no (integer-labelled) metadata. Like the other
    // trackers it re-folds the post-bootstrap tail, so a snapshot-bootstrapped index holds only
    // post-snapshot metadata; a from-genesis fold holds it all.
    REASONS.put(
        "transaction.metadata",
        "served from the per-tx TxMetadataProjection (a rollback-aware fold of each tx's"
            + " auxiliary-data label map, cardanoscan no-schema JSON) when wired; null when the"
            + " projection is not wired or the transaction carries no metadata");
    // Asset — on-chain CIP-25/68 metadata is now SERVED (task #66): CIP-25 from the mint-time
    // label-721 snapshot (AssetMetadataProjection, rollback-aware) and CIP-68 from the live
    // reference-NFT inline datum (resolved at query time). The field is null only when the asset
    // carries no on-chain metadata AND no off-chain source is wired. PARTIAL: the CIP-26 off-chain
    // token-registry (ticker/decimals/logo) is a documented seam (OffChainTokenMetadataSource) —
    // the default build ships no network-backed source, so those off-chain-only fields stay absent
    // unless a deployment wires one in.
    REASONS.put(
        "asset.metadata",
        "on-chain CIP-25 (mint-time label-721 snapshot) + CIP-68 (live reference-NFT datum) are"
            + " served when the AssetMetadataProjection is wired; null when the asset carries no"
            + " on-chain metadata. PARTIAL: the CIP-26 off-chain registry (ticker/decimals/logo) is"
            + " a seam (OffChainTokenMetadataSource), not wired in the default network-free build");
    // Pool stats / reward account / network state / epoch — the ledger-epoch/reward state
    // (ADR-0011), now SERVED from the ledger-accounting projection when it is wired; the reasons
    // here document the JSON null carried only when it is absent (or, for pool.activeStake, when
    // the
    // set snapshot is not yet seeded).
    REASONS.put(
        "pool.liveStake",
        "served from the accounting projection: the live delegated stake (Σ over the pool's"
            + " delegators of UTxO coin + reward balance, current ledger state — cardano-ledger"
            + " poolsByTotalStakeFraction); null when no accounting is wired");
    REASONS.put(
        "pool.activePledge",
        "served from the accounting projection: Σ of the pool owners' live stake that delegates to"
            + " the pool (cardano-ledger accOwnerStake); null when no accounting is wired");
    REASONS.put(
        "pool.saturationLevel",
        "served from the accounting projection: liveStake / (circulation / nOpt), circulation ="
            + " maxLovelaceSupply − reserves (cardano-ledger maxPool', z0 = 1/nOpt); null when no"
            + " accounting / circulation / nOpt is available");
    // pool.lifetimeBlocks + pool.currentEpochBlocks are now served from the ledger-accounting
    // projection when it is wired (task #22 — the monotone lifetime accumulator + nesBcur); null
    // only when no accounting is wired. Lifetime *rewards* stay genuinely stubbed.
    REASONS.put(
        "pool.lifetimeRewards",
        "attributing the per-credential reward Result (leader → operator, member → each delegator)"
            + " to a pool needs the per-epoch go-snapshot delegation graph, which the accounting"
            + " projection does not retain; not derivable from the current bean-index substrate");
    REASONS.put(
        "pool.activeStake",
        "served from the accounting projection: the frozen set stake snapshot (σ) that drives this"
            + " epoch's leader election (cardano-ledger nesPd = calculatePoolDistr ssStakeSet);"
            + " null when no accounting is wired or the mark/set/go snapshots are not yet seeded");
    REASONS.put(
        "rewardAccount.status",
        "served from the accounting projection's registered-stake set (cardano-ledger: registered ⇔"
            + " credential ∈ dom(rewards) in the DState UMap — the projection folds the"
            + " reg_cert/unreg_cert certs): registered/deregistered when wired, null when absent. A"
            + " snapshot-bootstrapped index may under-report a pre-snapshot registration that never"
            + " delegated; a from-genesis fold tracks every cert exactly");
    REASONS.put(
        "rewardAccount.stake",
        "served from the accounting projection: the credential's live stake (UTxO coin + reward"
            + " balance) when wired; null when no accounting is wired");
    REASONS.put(
        "rewardAccount.rewardsAvailable",
        "served from the accounting projection's reward balance when wired; null when no accounting"
            + " is wired");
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
    // Network ada-pots — SERVED from the accounting projection's pots when wired (cardano-ledger
    // circulation = maxLovelaceSupply − reserves); the reason documents the null carried when the
    // accounting projection (hence the pots) is absent.
    REASONS.put(
        "network.circulatingSupply",
        "served from the accounting projection's ada-pots (maxLovelaceSupply − reserves) when"
            + " wired; null when no accounting is wired");
    REASONS.put(
        "network.reserves",
        "served from the accounting projection's ada-pots when wired; null when no accounting is"
            + " wired");
    REASONS.put(
        "network.treasury",
        "served from the accounting projection's ada-pots when wired; null when no accounting is"
            + " wired");
    // Network protocol parameters (task #57/#59) — served in one of two provenance modes:
    //   * COMPLETE — the full Conway pparams decoded from the bootstrap snapshot
    //     (SnapshotLoader.loadProtocolParams) when the ledger-accounting projection is
    //     snapshot-seeded; every cardanoscan field (execution prices included, task #59) is served.
    //   * PARTIAL — a from-genesis seed (the deployed indexers): the Shelley-era fields the
    //     shelley-genesis carries (minFeeA/minFeeB/keyDeposit/poolDeposit/maxTxSize) are served,
    // but
    //     the later-era fields (utxoCostPerByte, collateralPercent, maxValueSize,
    // maxCollateralInputs,
    //     priceMem, priceSteps, govActionDeposit) are ABSENT from a Shelley genesis and stay null.
    // The whole block is null only on a checkpoint-restored path with no pparams. A PARTIAL value
    // is
    // AS-OF GENESIS: the from-genesis fold does not re-apply the pre-Conway update proposals or the
    // Conway ParameterChange enactments it folds, so it may lag later governance parameter changes
    // (in practice the served Shelley-era fields are unchanged since Shelley on every network).
    REASONS.put(
        "network.protocolParams",
        "served from the bootstrap-snapshot ProtocolParams (complete set) when snapshot-seeded, or"
            + " from the shelley-genesis (partial — Shelley-era fields only, as-of genesis, may lag"
            + " later governance changes) on the from-genesis path; null (whole block) only on a"
            + " checkpoint-restored path with no decoded pparams");
    // The later-era fields are absent from a Shelley genesis, so on the PARTIAL (from-genesis) path
    // they are served as documented null stubs (they are served for real from a COMPLETE snapshot).
    for (String laterEra :
        new String[] {
          "utxoCostPerByte",
          "collateralPercent",
          "maxValueSize",
          "maxCollateralInputs",
          "govActionDeposit"
        }) {
      REASONS.put(
          "network.protocolParams." + laterEra,
          "a later-era protocol parameter absent from the shelley-genesis; served from a complete"
              + " snapshot-decoded pparams set, null on the partial from-genesis seed (task #59)");
    }
    // Execution-unit prices (idx 16) ARE now decoded (task #59) and served as decimals from a
    // COMPLETE snapshot; they are null on the PARTIAL from-genesis seed (a Shelley genesis carries
    // no execution prices) and on a pre-Alonzo snapshot whose pparams array stops short of idx 16.
    REASONS.put(
        "network.protocolParams.priceMem",
        "execution-unit prices are decoded from a complete snapshot's pparams (Conway idx 16, task"
            + " #59); null on the partial from-genesis seed (Shelley genesis has no prices) or a"
            + " pre-Alonzo snapshot");
    REASONS.put(
        "network.protocolParams.priceSteps",
        "execution-unit prices are decoded from a complete snapshot's pparams (Conway idx 16, task"
            + " #59); null on the partial from-genesis seed (Shelley genesis has no prices) or a"
            + " pre-Alonzo snapshot");
    // Per settled epoch, activeStake/poolCount/blockCount/txCount/fees/rewards are now retained
    // (LedgerAccountingHistory); start/end time are served when a genesis wall-clock is wired.
    REASONS.put(
        "epoch.aggregates",
        "settled-epoch activeStake/poolCount/blockCount/txCount/fees/rewards are retained per epoch"
            + " (LedgerAccountingHistory); start/end time need the genesis wall-clock");
    // epoch.startTime/endTime are served (all epochs) when a genesis-derived EpochTime is installed
    // on the accounting projection (tasks #21/#64 — era-aware, so mainnet's Byron prefix is handled
    // too); null only when no genesis wall-clock is wired.
    REASONS.put(
        "epoch.startTime",
        "served from the era-aware genesis wall-clock (uniform on the testnets, Byron-prefix on"
            + " mainnet) when a genesis is wired; null when none is (task #64)");
    REASONS.put(
        "epoch.endTime",
        "served from the era-aware genesis wall-clock when a genesis is wired; null when none is");
    // A DRep's stake-weighted voting power on /drep/:x IS served (Σ set-snapshot active stake of
    // the credentials vote-delegated to it, via GovernanceStateTracker + the accounting stake
    // snapshot) when both are wired+seeded; it falls back to null otherwise. The per-action RATIFY
    // tally on /govAction/:x's votingPower is now served too (task #70): the DRep + SPO accepted
    // ratios, assembled from the vote-delegation graph + the accounting set-snapshot/pool stake
    // (BeanRatifyInputs → VoteTally). PARTIAL: the committee accepted ratio stays null — the
    // enacted
    // constitutional-committee membership is ratification state task #69 supplies (see
    // governance.committeeState). Null (whole votingPower) when the graph or accounting is absent.
    REASONS.put(
        "governance.votingPower",
        "DRep voting power on /drep/:x + the per-action DRep/SPO accepted ratios on"
            + " /govAction/:x are served from the vote-delegation graph weighted by the ledger"
            + " set-snapshot / per-pool set stake when the accounting projection is seeded (else"
            + " null); PARTIAL: the per-action committee ratio stays null pending the enacted"
            + " committee state (task #69)");
    // The current constitutional-committee state IS served on /governance/committee (task #69) from
    // the CommitteeStateTracker (the seeded committee folded with the auth_committee_hot /
    // resign_committee_cold certs, each member's active/expired status evaluated against the
    // current
    // epoch) when the tracker is wired; the field is null only when it is absent. PARTIAL:
    // ENACTMENT of a proposed update_committee / no_confidence (add/remove members, set threshold,
    // dissolve the committee) is gated on the ratify wiring (tasks #68/#71) — RATIFY/ENACT is out
    // of
    // the accounting scope (ADR-0033); until it lands, the served committee is the seed + certs the
    // ledger holds between enactments (the enactment fold path exists and is unit-tested but has no
    // production caller yet).
    REASONS.put(
        "governance.committeeState",
        "the constitutional-committee members (cold → hot credential + term epoch), quorum"
            + " threshold, and standing are served on /governance/committee from the"
            + " CommitteeStateTracker (seeded committee + auth_committee_hot/resign_committee_cold"
            + " certs, statuses as-of the current epoch) when wired, else null; PARTIAL — enacting"
            + " a proposed update_committee/no_confidence is gated on the ratify wiring (#68/#71,"
            + " ADR-0033)");
  }

  /** The reason a given stub key is null, or a generic note when the key is not pre-registered. */
  public static String reason(String key) {
    return REASONS.getOrDefault(key, "not derivable from the current bean-index substrate");
  }

  /**
   * The live set of registered stub keys ({@code "<resource>.<field-path>"}) — the single source of
   * truth for "which cardanoscan fields does bean deliberately null-stub". The golden-vectors test
   * reads this so a stubbed field is never scored as a value mismatch, and so <em>un-stubbing</em>
   * a field (removing its key here + serving it for real) automatically re-enables that field's
   * golden check with no test edit. Unmodifiable and iteration-ordered (matches {@link
   * #notesJson()}).
   */
  public static Set<String> registeredKeys() {
    return Collections.unmodifiableSet(REASONS.keySet());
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
