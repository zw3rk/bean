// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// Koios <-> Kalxas API parity manifest.
//
// This is the SINGLE SOURCE OF TRUTH for "can Kalxas serve the same surface as Koios?". It enumerates
// every endpoint of the public Koios REST API (the Cardano standard read API, api.koios.rest, pinned at
// OpenAPI spec version v1.4.0 -- 11 categories) and records, for each, how the Kalxas Worker
// (cloud/sentry-api-cf/src/worker.ts, deployed at sentry-api.kalxas.com) currently maps onto it.
//
// The companion test (koios-parity.test.ts) drives EVERYTHING off this array:
//   - `covered`/`partial` -> the mapped Kalxas route is invoked against the Worker and MUST serve (200).
//   - `missing` + feasible (`yes`/`partial`) -> a TODO test: the *target* Kalxas route does not exist
//     yet, so it is tracked as backlog (turns green when someone implements it -> drop the TODO flag).
//   - `missing` + `feasible: "no"`, or `out-of-scope` -> a SKIP with the reason (data Kalxas's
//     ClickHouse/bean-index substrate does not hold, or a deliberate product-boundary exclusion).
//
// `feasible` answers "does Kalxas's data substrate (the bean-index projections + the sentry ClickHouse
// schema) already hold what this endpoint needs?", independent of whether a route exists yet:
//   yes     - bean-index indexes it directly (UTxO by address/credential/asset/txin, asset supply &
//             holders, scripts, datums, tx location, ada-handles).
//   partial - some of it is present (e.g. current delegation but not reward history; block-producer
//             counts in a recent window but not the full per-epoch pool history; tabled gov proposals
//             & votes but no aggregated voting power).
//   no      - needs ledger epoch-boundary / reward state or live node LSQ that the indexer deliberately
//             does not retain (rewards, treasury/reserves, epoch params, stake snapshots, committee).
//
// Provenance of the three catalogs this reconciles:
//   - Koios endpoints: api.koios.rest OpenAPI spec v1.4.0 (102 endpoints across 11 categories).
//   - Kalxas routes:   cloud/sentry-api-cf/src/worker.ts + config/sentry-clickhouse/schema.sql.
//   - Feasibility:     bean-index QueryIndex / LedgerProjection / AssetAnalytics / HandleResolver.
// See lode/reports/2026-06-29-koios-kalxas-parity.md for the prose gap analysis.

export type Coverage = "covered" | "partial" | "missing" | "out-of-scope";
export type Feasible = "yes" | "partial" | "no";

export interface KoiosEndpoint {
  /** Koios category tag (Network, Epoch, Block, Transactions, Address, Stake Account, Asset, Pool, Script, Governance, Ogmios). */
  category: string;
  method: "GET" | "POST";
  /** The Koios path, e.g. "/tip", "/address_info". Unique across the manifest. */
  koios: string;
  /** How Kalxas maps onto this endpoint today. */
  status: Coverage;
  /** The Kalxas route that serves (covered/partial) or the *proposed* target route (missing). null when out-of-scope. */
  kalxas: string | null;
  /** A concrete request path the live Worker serves TODAY (200). Set for covered/partial; null otherwise. */
  sample: string | null;
  /** Does Kalxas's data substrate already hold what this endpoint needs? */
  feasible: Feasible;
  /** One-line reconciliation note. */
  note: string;
}

// Sample-request fixtures. These only need to pass the Worker's parameter validators so the route
// RESOLVES (the test stubs ClickHouse, so row content is irrelevant -- we assert the route is wired,
// not its data). 64-hex hash, 56-hex policy, and a hex/dot/pipe pair all satisfy the Worker regexes.
const HASH64 = "0".repeat(64);
const POLICY56 = "0".repeat(56);
// "2222.ab|ada" url-encoded: '|' -> %7C. Decodes back to a string matching /^[0-9a-f.|]+$/ (a,d,b all hex).
const PAIR = "2222.ab%7Cada";

export const KOIOS_ENDPOINTS: readonly KoiosEndpoint[] = [
  // ----------------------------------------------------------------------------------------------
  // Network
  // ----------------------------------------------------------------------------------------------
  {
    category: "Network", method: "GET", koios: "/tip", status: "partial",
    kalxas: "/v1/chain", sample: "/v1/chain?network=mainnet", feasible: "yes",
    note: "/v1/chain exposes the windowed tip (recent blocks + settle depth K), not Koios's tip shape (epoch_no, abs_slot, block_time).",
  },
  {
    category: "Network", method: "GET", koios: "/era_summaries", status: "missing",
    kalxas: "/v1/network/era-summaries", sample: null, feasible: "partial",
    note: "Era boundaries are known to the node, but not stored in the sentry ClickHouse; would be served from bean-index era history.",
  },
  {
    category: "Network", method: "GET", koios: "/genesis", status: "missing",
    kalxas: "/v1/network/genesis", sample: null, feasible: "no",
    note: "Genesis parameters are config, not indexed chain data.",
  },
  {
    category: "Network", method: "GET", koios: "/totals", status: "missing",
    kalxas: "/v1/network/totals", sample: null, feasible: "no",
    note: "Circulating/treasury/reserves/rewards are ledger epoch-boundary accounting the indexer does not retain.",
  },
  {
    category: "Network", method: "GET", koios: "/param_updates", status: "missing",
    kalxas: "/v1/network/param-updates", sample: null, feasible: "no",
    note: "Protocol-parameter update proposals require ledger state tracking not present in the index.",
  },
  {
    category: "Network", method: "GET", koios: "/cli_protocol_params", status: "missing",
    kalxas: "/v1/network/protocol-params", sample: null, feasible: "partial",
    note: "Current protocol params are available via bean-index node LSQ but are not in the sentry ClickHouse.",
  },
  {
    category: "Network", method: "GET", koios: "/reserve_withdrawals", status: "missing",
    kalxas: "/v1/network/reserve-withdrawals", sample: null, feasible: "no",
    note: "Reserve withdrawals are ledger MIR/reward accounting, not indexed.",
  },
  {
    category: "Network", method: "GET", koios: "/treasury_withdrawals", status: "missing",
    kalxas: "/v1/network/treasury-withdrawals", sample: null, feasible: "no",
    note: "Treasury withdrawals are ledger accounting, not indexed.",
  },

  // ----------------------------------------------------------------------------------------------
  // Epoch
  // ----------------------------------------------------------------------------------------------
  {
    category: "Epoch", method: "GET", koios: "/epoch_info", status: "missing",
    kalxas: "/v1/epoch/info", sample: null, feasible: "no",
    note: "Per-epoch aggregates (fees, output, active stake) are ledger epoch-boundary state.",
  },
  {
    category: "Epoch", method: "GET", koios: "/epoch_params", status: "missing",
    kalxas: "/v1/epoch/params", sample: null, feasible: "partial",
    note: "Current params come from node LSQ; historical per-epoch params are not indexed.",
  },
  {
    category: "Epoch", method: "GET", koios: "/epoch_block_protocols", status: "missing",
    kalxas: "/v1/epoch/block-protocols", sample: null, feasible: "no",
    note: "OUT-OF-SCOPE for the current substrate: needs the per-block header protocol-version indexed + an epoch→slot map; not retained today (a scoped future increment, ADR-0031 addendum).",
  },

  // ----------------------------------------------------------------------------------------------
  // Block
  // ----------------------------------------------------------------------------------------------
  {
    category: "Block", method: "GET", koios: "/blocks", status: "partial",
    kalxas: "/v1/chain", sample: "/v1/chain?network=mainnet", feasible: "yes",
    note: "/v1/chain returns the recent windowed block list; not a full paginated, all-history block summary.",
  },
  {
    category: "Block", method: "POST", koios: "/block_info", status: "partial",
    kalxas: "/v1/blocks/<hash>", sample: `/v1/blocks/${HASH64}`, feasible: "partial",
    note: "/v1/blocks/<hash> gives tx_count, body size and multi-sensor diffusion; lacks Koios fields (epoch, leader vrf, op_cert, parent).",
  },
  {
    category: "Block", method: "POST", koios: "/block_txs", status: "covered",
    kalxas: "/v1/blocks/<hash>", sample: `/v1/blocks/${HASH64}`, feasible: "yes",
    note: "/v1/blocks/<hash>.contents.tx_ids is the list of tx hashes in the block.",
  },
  {
    category: "Block", method: "POST", koios: "/block_tx_cbor", status: "partial",
    kalxas: "/v1/block-contents", sample: `/v1/block-contents?network=mainnet&hash=${HASH64}`, feasible: "yes",
    note: "Raw block CBOR is content-addressed at the coordinator (/v1/bodies/<net>/block/<hash>); /v1/block-contents decodes it. Per-tx raw CBOR not split out.",
  },
  {
    category: "Block", method: "POST", koios: "/block_tx_info", status: "partial",
    kalxas: "/v1/block-contents", sample: `/v1/block-contents?network=mainnet&hash=${HASH64}`, feasible: "yes",
    note: "/v1/block-contents returns per-tx in/out/fee/scripts/redeemers (Koios deprecates this in favour of tx_info).",
  },

  // ----------------------------------------------------------------------------------------------
  // Transactions
  // ----------------------------------------------------------------------------------------------
  {
    category: "Transactions", method: "POST", koios: "/utxo_info", status: "missing",
    kalxas: "/v1/utxo", sample: null, feasible: "yes",
    note: "bean-index resolves a UTxO by output ref (QueryIndex.getMatch); no Worker route exposes it yet.",
  },
  {
    category: "Transactions", method: "POST", koios: "/tx_cbor", status: "partial",
    kalxas: "/v1/block-contents", sample: `/v1/block-contents?network=mainnet&hash=${HASH64}`, feasible: "yes",
    note: "Raw tx CBOR lives in the coordinator block bodies; no by-txid CBOR route on the Worker.",
  },
  {
    category: "Transactions", method: "POST", koios: "/tx_info", status: "partial",
    kalxas: "/v1/tx-detail", sample: `/v1/tx-detail?network=mainnet&hash=${HASH64}&tx=0`, feasible: "yes",
    note: "/v1/tx-detail decodes one tx (ins/outs/mint/redeemers/scripts) but is keyed by block-hash+tx-index, not by txid like Koios.",
  },
  {
    category: "Transactions", method: "POST", koios: "/tx_metadata", status: "missing",
    kalxas: "/v1/tx/metadata", sample: null, feasible: "yes",
    note: "bean-index indexes aux metadata (QueryIndex.metadata); no Worker route yet.",
  },
  {
    category: "Transactions", method: "GET", koios: "/tx_metalabels", status: "missing",
    kalxas: "/v1/tx/metalabels", sample: null, feasible: "yes",
    note: "Distinct metadata labels are derivable from the indexed metadata.",
  },
  {
    category: "Transactions", method: "GET", koios: "/tx_by_metalabel", status: "missing",
    kalxas: "/v1/tx/by-metalabel", sample: null, feasible: "yes",
    note: "Reverse lookup label -> tx hashes; derivable from indexed metadata.",
  },
  {
    category: "Transactions", method: "POST", koios: "/submittx", status: "out-of-scope",
    kalxas: null, sample: null, feasible: "no",
    note: "PRODUCT BOUNDARY: Kalxas is read-only market intelligence and must never construct/submit transactions (kalxas-taptools-plus-roadmap.md).",
  },
  {
    category: "Transactions", method: "POST", koios: "/tx_status", status: "partial",
    kalxas: "/v1/tx/<txId>", sample: `/v1/tx/${HASH64}`, feasible: "yes",
    note: "/v1/tx/<txId> returns the block(s) a tx landed in; confirmation depth is derivable from tip - block_no.",
  },
  {
    category: "Transactions", method: "GET", koios: "/tx_outs_epoch", status: "missing",
    kalxas: "/v1/tx/outs-epoch", sample: null, feasible: "no",
    note: "OUT-OF-SCOPE for the current substrate: an unbounded epoch-scoped output scan + an epoch→slot genesis map the index lacks; low value (a scoped future increment, ADR-0031 addendum).",
  },
  {
    category: "Transactions", method: "POST", koios: "/tx_utxos", status: "missing",
    kalxas: "/v1/utxo", sample: null, feasible: "yes",
    note: "Deprecated alias of utxo_info; same data available from the index.",
  },

  // ----------------------------------------------------------------------------------------------
  // Address
  // ----------------------------------------------------------------------------------------------
  {
    category: "Address", method: "GET", koios: "/address_list", status: "missing",
    kalxas: "/v1/address/list", sample: null, feasible: "no",
    note: "OUT-OF-SCOPE for the current substrate: whole-chain address enumeration would OOM via allMatches(); needs a paged distinct-key index iterator (a scoped future increment); low value.",
  },
  {
    category: "Address", method: "POST", koios: "/address_info", status: "missing",
    kalxas: "/v1/address/info", sample: null, feasible: "yes",
    note: "Balance + stake + UTxO set per address: QueryIndex.matchesByAddress already provides this.",
  },
  {
    category: "Address", method: "POST", koios: "/address_utxos", status: "missing",
    kalxas: "/v1/address/utxos", sample: null, feasible: "yes",
    note: "QueryIndex.matchesByAddress with spent filter.",
  },
  {
    category: "Address", method: "POST", koios: "/address_outputs", status: "missing",
    kalxas: "/v1/address/outputs", sample: null, feasible: "yes",
    note: "Outputs created at an address; derivable from the by-address index.",
  },
  {
    category: "Address", method: "POST", koios: "/credential_utxos", status: "missing",
    kalxas: "/v1/credential/utxos", sample: null, feasible: "yes",
    note: "QueryIndex.matchesByPaymentCredential.",
  },
  {
    category: "Address", method: "POST", koios: "/address_txs", status: "missing",
    kalxas: "/v1/address/txs", sample: null, feasible: "yes",
    note: "createdBy/spentBy over the by-address match set.",
  },
  {
    category: "Address", method: "POST", koios: "/credential_txs", status: "missing",
    kalxas: "/v1/credential/txs", sample: null, feasible: "yes",
    note: "Same, keyed by payment credential.",
  },
  {
    category: "Address", method: "POST", koios: "/address_assets", status: "missing",
    kalxas: "/v1/address/assets", sample: null, feasible: "yes",
    note: "Native assets held at an address; aggregate over the by-address match set's MultiAsset.",
  },

  // ----------------------------------------------------------------------------------------------
  // Stake Account
  // ----------------------------------------------------------------------------------------------
  {
    category: "Stake Account", method: "GET", koios: "/account_list", status: "missing",
    kalxas: "/v1/account/list", sample: null, feasible: "no",
    note: "OUT-OF-SCOPE for the current substrate: whole-chain stake-account enumeration; needs a paged distinct-key iterator over the by-stake index (a scoped future increment); low value.",
  },
  {
    category: "Stake Account", method: "POST", koios: "/account_info", status: "missing",
    kalxas: "/v1/account/info", sample: null, feasible: "partial",
    note: "Delegation + controlled UTxO balance are available; rewards/withdrawable balance need ledger reward state (not indexed).",
  },
  {
    category: "Stake Account", method: "POST", koios: "/account_info_cached", status: "missing",
    kalxas: "/v1/account/info", sample: null, feasible: "partial",
    note: "Cached variant of account_info; same feasibility.",
  },
  {
    category: "Stake Account", method: "POST", koios: "/account_utxos", status: "missing",
    kalxas: "/v1/account/utxos", sample: null, feasible: "yes",
    note: "QueryIndex.matchesByStakeCredential.",
  },
  {
    category: "Stake Account", method: "GET", koios: "/account_txs", status: "missing",
    kalxas: "/v1/account/txs", sample: null, feasible: "yes",
    note: "Txs touching any address under a stake credential; via the by-stake match set.",
  },
  {
    category: "Stake Account", method: "POST", koios: "/account_rewards", status: "missing",
    kalxas: "/v1/account/rewards", sample: null, feasible: "no",
    note: "Reward history is ledger epoch-boundary reward state the indexer does not retain (use node LSQ).",
  },
  {
    category: "Stake Account", method: "POST", koios: "/account_reward_history", status: "missing",
    kalxas: "/v1/account/rewards", sample: null, feasible: "no",
    note: "Non-deprecated successor to account_rewards; same gap.",
  },
  {
    category: "Stake Account", method: "POST", koios: "/account_updates", status: "missing",
    kalxas: "/v1/account/updates", sample: null, feasible: "no",
    note: "OUT-OF-SCOPE for the current substrate: the per-account reg/dereg/deleg EVENT log needs a dedicated heap-safe cert-event index (a scoped future increment, ADR-0031 addendum). Current delegation STATE is served via account_info; withdrawals need reward state.",
  },
  {
    category: "Stake Account", method: "POST", koios: "/account_update_history", status: "missing",
    kalxas: "/v1/account/updates", sample: null, feasible: "no",
    note: "Non-deprecated successor to account_updates; same out-of-scope disposition (needs a cert-event index).",
  },
  {
    category: "Stake Account", method: "POST", koios: "/account_addresses", status: "missing",
    kalxas: "/v1/account/addresses", sample: null, feasible: "yes",
    note: "Addresses sharing a stake credential; via the by-stake index.",
  },
  {
    category: "Stake Account", method: "POST", koios: "/account_assets", status: "missing",
    kalxas: "/v1/account/assets", sample: null, feasible: "yes",
    note: "Native assets across all addresses under a stake credential.",
  },
  {
    category: "Stake Account", method: "POST", koios: "/account_history", status: "missing",
    kalxas: "/v1/account/stake-history", sample: null, feasible: "no",
    note: "Active stake per epoch is epoch-boundary snapshot state (not indexed).",
  },
  {
    category: "Stake Account", method: "POST", koios: "/account_stake_history", status: "missing",
    kalxas: "/v1/account/stake-history", sample: null, feasible: "no",
    note: "Non-deprecated successor to account_history; same gap.",
  },

  // ----------------------------------------------------------------------------------------------
  // Asset
  // ----------------------------------------------------------------------------------------------
  {
    category: "Asset", method: "GET", koios: "/asset_list", status: "partial",
    kalxas: "/v1/cnt/tokens", sample: "/v1/cnt/tokens?network=mainnet", feasible: "yes",
    note: "/v1/cnt/tokens lists tokens (top 100 by holders/supply); a full paginated policy+name list is derivable from mintedAssets().",
  },
  {
    category: "Asset", method: "GET", koios: "/policy_asset_list", status: "missing",
    kalxas: "/v1/policy/assets", sample: null, feasible: "yes",
    note: "QueryIndex.matchesByPolicy enumerates assets under a policy.",
  },
  {
    category: "Asset", method: "GET", koios: "/asset_token_registry", status: "partial",
    kalxas: "/v1/cnt/token", sample: `/v1/cnt/token?network=mainnet&policy=${POLICY56}&name=abcd`, feasible: "yes",
    note: "cnt_asset carries CIP-26 registry fields (ticker, decimals, name, logo); /v1/cnt/token serves the per-asset row.",
  },
  {
    category: "Asset", method: "POST", koios: "/asset_info", status: "partial",
    kalxas: "/v1/cnt/token", sample: `/v1/cnt/token?network=mainnet&policy=${POLICY56}&name=abcd`, feasible: "yes",
    note: "/v1/cnt/token gives supply, holder_count, first_mint_slot, fingerprint, registry metadata; missing mint-tx/initial-mint-tx detail.",
  },
  {
    category: "Asset", method: "POST", koios: "/asset_utxos", status: "missing",
    kalxas: "/v1/asset/utxos", sample: null, feasible: "yes",
    note: "QueryIndex.matchesByAsset.",
  },
  {
    category: "Asset", method: "GET", koios: "/asset_history", status: "missing",
    kalxas: "/v1/asset/history", sample: null, feasible: "yes",
    note: "Mint/burn history is derivable from the indexed ApplyMint mutations.",
  },
  {
    category: "Asset", method: "GET", koios: "/asset_addresses", status: "missing",
    kalxas: "/v1/asset/addresses", sample: null, feasible: "yes",
    note: "AssetAnalytics.holders enumerates holding addresses + quantities.",
  },
  {
    category: "Asset", method: "GET", koios: "/asset_nft_address", status: "missing",
    kalxas: "/v1/asset/nft-address", sample: null, feasible: "yes",
    note: "The single current holder of an NFT; AssetAnalytics.holders with supply 1.",
  },
  {
    category: "Asset", method: "GET", koios: "/policy_asset_addresses", status: "missing",
    kalxas: "/v1/policy/asset-addresses", sample: null, feasible: "yes",
    note: "Holders + quantity per asset under a policy.",
  },
  {
    category: "Asset", method: "GET", koios: "/policy_asset_info", status: "missing",
    kalxas: "/v1/policy/asset-info", sample: null, feasible: "yes",
    note: "Detailed info for all assets under a policy; derivable per-asset.",
  },
  {
    category: "Asset", method: "GET", koios: "/policy_asset_mints", status: "missing",
    kalxas: "/v1/policy/asset-mints", sample: null, feasible: "yes",
    note: "Mint/burn counts per asset under a policy; from indexed mints.",
  },
  {
    category: "Asset", method: "GET", koios: "/asset_summary", status: "partial",
    kalxas: "/v1/cnt/token", sample: `/v1/cnt/token?network=mainnet&policy=${POLICY56}&name=abcd`, feasible: "partial",
    note: "/v1/cnt/token gives holder_count; total-tx-count and unique-wallet-over-time need an asset_txs scan not yet exposed.",
  },
  {
    category: "Asset", method: "GET", koios: "/asset_txs", status: "missing",
    kalxas: "/v1/asset/txs", sample: null, feasible: "yes",
    note: "Tx hashes touching an asset; from the by-asset match set.",
  },

  // ----------------------------------------------------------------------------------------------
  // Pool
  // ----------------------------------------------------------------------------------------------
  {
    category: "Pool", method: "GET", koios: "/pool_list", status: "partial",
    kalxas: "/v1/pools", sample: "/v1/pools?network=mainnet", feasible: "partial",
    note: "/v1/pools lists block-producing pools (recent window) with ticker/name; the full registered-pool list lives in pool_dim/LedgerProjection but is not served as such.",
  },
  {
    category: "Pool", method: "POST", koios: "/pool_info", status: "missing",
    kalxas: "/v1/pool/info", sample: null, feasible: "partial",
    note: "pool_dim/LedgerProjection hold pledge/cost/margin/owners/relays/metadata; live stake & rewards are ledger state. No dedicated route yet.",
  },
  {
    category: "Pool", method: "GET", koios: "/pool_stake_snapshot", status: "missing",
    kalxas: "/v1/pool/stake-snapshot", sample: null, feasible: "no",
    note: "Mark/Set/Go stake snapshots are epoch-boundary ledger state.",
  },
  {
    category: "Pool", method: "GET", koios: "/pool_delegators", status: "missing",
    kalxas: "/v1/pool/delegators", sample: null, feasible: "partial",
    note: "Current delegators are a reverse index over LedgerProjection.delegations; live stake amount needs reward state.",
  },
  {
    category: "Pool", method: "GET", koios: "/pool_delegators_history", status: "missing",
    kalxas: "/v1/pool/delegators-history", sample: null, feasible: "no",
    note: "Per-epoch delegator history needs epoch snapshots.",
  },
  {
    category: "Pool", method: "GET", koios: "/pool_invalid_delegators", status: "missing",
    kalxas: "/v1/pool/invalid-delegators", sample: null, feasible: "no",
    note: "Invalid-delegator computation is ledger epoch-boundary state.",
  },
  {
    category: "Pool", method: "GET", koios: "/pool_blocks", status: "partial",
    kalxas: "/v1/pools", sample: "/v1/pools?network=mainnet", feasible: "partial",
    note: "/v1/pools gives recent-window block counts per producer; full per-epoch block history is not retained in ClickHouse.",
  },
  {
    category: "Pool", method: "POST", koios: "/pool_owner_history", status: "missing",
    kalxas: "/v1/pool/owner-history", sample: null, feasible: "partial",
    note: "Owners come from pool registration certs (LedgerProjection); historical stake needs epoch state.",
  },
  {
    category: "Pool", method: "GET", koios: "/pool_history", status: "missing",
    kalxas: "/v1/pool/history", sample: null, feasible: "no",
    note: "Per-epoch stake/blocks/reward history is ledger epoch-boundary state.",
  },
  {
    category: "Pool", method: "GET", koios: "/pool_updates", status: "missing",
    kalxas: "/v1/pool/updates", sample: null, feasible: "partial",
    note: "Pool registration/update certs are tracked in LedgerProjection / pool_dim valid_from_epoch.",
  },
  {
    category: "Pool", method: "GET", koios: "/pool_registrations", status: "missing",
    kalxas: "/v1/pool/registrations", sample: null, feasible: "partial",
    note: "Registrations in an epoch; from indexed pool certs.",
  },
  {
    category: "Pool", method: "GET", koios: "/pool_retirements", status: "missing",
    kalxas: "/v1/pool/retirements", sample: null, feasible: "partial",
    note: "Retirement certs are tracked (pool_dim retired_epoch).",
  },
  {
    category: "Pool", method: "GET", koios: "/pool_relays", status: "missing",
    kalxas: "/v1/pool/relays", sample: null, feasible: "partial",
    note: "Relays are in pool_dim/LedgerProjection pool params; no route surfaces them yet.",
  },
  {
    category: "Pool", method: "GET", koios: "/pool_groups", status: "missing",
    kalxas: "/v1/pool/groups", sample: null, feasible: "no",
    note: "Pool groups are a curated off-chain (mainnet-only) dataset Koios maintains; out of indexer scope.",
  },
  {
    category: "Pool", method: "POST", koios: "/pool_metadata", status: "partial",
    kalxas: "/v1/pools", sample: "/v1/pools?network=mainnet", feasible: "yes",
    note: "/v1/pools surfaces ticker/pool_name from the verified metadata_anchor archive; a full on+off-chain pool_metadata route is not split out.",
  },
  {
    category: "Pool", method: "GET", koios: "/pool_calidus_keys", status: "missing",
    kalxas: "/v1/pool/calidus-keys", sample: null, feasible: "no",
    note: "Calidus (CIP-0088) key registry is a specialised off-chain dataset; not indexed.",
  },

  // ----------------------------------------------------------------------------------------------
  // Script
  // ----------------------------------------------------------------------------------------------
  {
    category: "Script", method: "POST", koios: "/script_info", status: "partial",
    kalxas: "/v1/scripts", sample: "/v1/scripts?network=mainnet", feasible: "yes",
    note: "/v1/scripts lists observed scripts (hash, type, label). bean-index has the full script bytes (QueryIndex.script) but the Worker route does not return CBOR/size/creation-tx yet.",
  },
  {
    category: "Script", method: "GET", koios: "/native_script_list", status: "partial",
    kalxas: "/v1/scripts", sample: "/v1/scripts?network=mainnet", feasible: "yes",
    note: "/v1/scripts includes native scripts (type field); a native-only filtered list + creation-tx is not yet a dedicated route.",
  },
  {
    category: "Script", method: "GET", koios: "/plutus_script_list", status: "partial",
    kalxas: "/v1/scripts", sample: "/v1/scripts?network=mainnet", feasible: "yes",
    note: "/v1/scripts includes plutus v1/v2/v3 (type field); a plutus-only filtered list + creation-tx is not yet a dedicated route.",
  },
  {
    category: "Script", method: "GET", koios: "/script_redeemers", status: "missing",
    kalxas: "/v1/script/redeemers", sample: null, feasible: "partial",
    note: "Redeemers are attached to spends (Match.spent.redeemer) and surfaced per-tx in /v1/tx-detail; a by-script-hash redeemer index is not built.",
  },
  {
    category: "Script", method: "POST", koios: "/reference_script_utxos", status: "missing",
    kalxas: "/v1/script/reference-utxos", sample: null, feasible: "yes",
    note: "Match carries the reference-script hash; UTxOs with a given reference script are derivable.",
  },
  {
    category: "Script", method: "GET", koios: "/script_utxos", status: "missing",
    kalxas: "/v1/script/utxos", sample: null, feasible: "yes",
    note: "UTxOs locked by a script address; via the by-payment-credential index.",
  },
  {
    category: "Script", method: "POST", koios: "/datum_info", status: "missing",
    kalxas: "/v1/datum", sample: null, feasible: "yes",
    note: "QueryIndex.datum resolves a datum by hash to its CBOR.",
  },

  // ----------------------------------------------------------------------------------------------
  // Governance (CIP-1694)
  // ----------------------------------------------------------------------------------------------
  {
    category: "Governance", method: "GET", koios: "/drep_epoch_summary", status: "missing",
    kalxas: "/v1/gov/drep-epoch-summary", sample: null, feasible: "no",
    note: "DRep voting-power totals per epoch need ledger stake-distribution state.",
  },
  {
    category: "Governance", method: "GET", koios: "/drep_list", status: "missing",
    kalxas: "/v1/gov/dreps", sample: null, feasible: "partial",
    note: "LedgerProjection.dreps holds the registered DRep set; activity/expiry need ledger state.",
  },
  {
    category: "Governance", method: "POST", koios: "/drep_info", status: "missing",
    kalxas: "/v1/gov/drep-info", sample: null, feasible: "partial",
    note: "Registration + anchor are tracked; live voting power is ledger state.",
  },
  {
    category: "Governance", method: "POST", koios: "/drep_metadata", status: "missing",
    kalxas: "/v1/gov/drep-metadata", sample: null, feasible: "partial",
    note: "DRep metadata anchors are tracked (LedgerProjection.drepAnchors) and archived; route not built.",
  },
  {
    category: "Governance", method: "GET", koios: "/drep_updates", status: "missing",
    kalxas: "/v1/gov/drep-updates", sample: null, feasible: "partial",
    note: "Reg/update/retire certs are derivable from indexed DRep certs.",
  },
  {
    category: "Governance", method: "GET", koios: "/drep_history", status: "missing",
    kalxas: "/v1/gov/drep-voting-power-history", sample: null, feasible: "no",
    note: "Deprecated; voting-power history is epoch-boundary stake state.",
  },
  {
    category: "Governance", method: "GET", koios: "/drep_voting_power_history", status: "missing",
    kalxas: "/v1/gov/drep-voting-power-history", sample: null, feasible: "no",
    note: "Per-epoch DRep voting power needs ledger stake distribution.",
  },
  {
    category: "Governance", method: "GET", koios: "/drep_votes", status: "missing",
    kalxas: "/v1/gov/drep-votes", sample: null, feasible: "partial",
    note: "Votes are tracked raw in GovState (LedgerProjection.governance().votes); a by-DRep index is not built.",
  },
  {
    category: "Governance", method: "GET", koios: "/drep_delegators", status: "missing",
    kalxas: "/v1/gov/drep-delegators", sample: null, feasible: "no",
    note: "DRep delegators + their stake need ledger stake state.",
  },
  {
    category: "Governance", method: "GET", koios: "/committee_info", status: "missing",
    kalxas: "/v1/gov/committee-info", sample: null, feasible: "no",
    note: "Constitutional committee membership is not tracked by the indexer.",
  },
  {
    category: "Governance", method: "GET", koios: "/committee_votes", status: "missing",
    kalxas: "/v1/gov/committee-votes", sample: null, feasible: "partial",
    note: "CC-hot votes appear in GovState votes, but member identity/mapping is not tracked.",
  },
  {
    category: "Governance", method: "GET", koios: "/proposal_list", status: "missing",
    kalxas: "/v1/gov/proposals", sample: null, feasible: "partial",
    note: "LedgerProjection.governance().tabledProposals holds the raw proposal procedures + anchors.",
  },
  {
    category: "Governance", method: "GET", koios: "/voter_proposal_list", status: "missing",
    kalxas: "/v1/gov/voter-proposals", sample: null, feasible: "partial",
    note: "Proposals a given voter can vote on; derivable from tabled proposals.",
  },
  {
    category: "Governance", method: "GET", koios: "/proposal_voting_summary", status: "missing",
    kalxas: "/v1/gov/proposal-voting-summary", sample: null, feasible: "partial",
    note: "Vote tallies per proposal are countable from GovState votes; stake-weighted power needs ledger state.",
  },
  {
    category: "Governance", method: "GET", koios: "/proposal_votes", status: "missing",
    kalxas: "/v1/gov/proposal-votes", sample: null, feasible: "partial",
    note: "Votes on a given proposal are in GovState; a by-proposal index is not built.",
  },
  {
    category: "Governance", method: "GET", koios: "/vote_list", status: "missing",
    kalxas: "/v1/gov/votes", sample: null, feasible: "partial",
    note: "All on-chain votes are tracked raw in GovState.votes.",
  },
  {
    category: "Governance", method: "GET", koios: "/pool_voting_power_history", status: "missing",
    kalxas: "/v1/gov/pool-voting-power-history", sample: null, feasible: "no",
    note: "Per-epoch pool voting power needs ledger stake state.",
  },
  {
    category: "Governance", method: "GET", koios: "/pool_votes", status: "missing",
    kalxas: "/v1/gov/pool-votes", sample: null, feasible: "partial",
    note: "SPO votes are in GovState; a by-pool index is not built.",
  },

  // ----------------------------------------------------------------------------------------------
  // Ogmios
  // ----------------------------------------------------------------------------------------------
  {
    category: "Ogmios", method: "POST", koios: "/ogmios", status: "out-of-scope",
    kalxas: null, sample: null, feasible: "yes",
    note: "NOT served by this ClickHouse-backed Worker -- but bean-index ALREADY implements an Ogmios JSON-RPC bridge + WebSocket firehose (--ogmios-port/--ogmios-ws-port; bean-index/README.md), so the READ methods (queryLedgerState/queryNetwork) are live on the bean-index node component, just on a different port than sentry-api.kalxas.com. submitTransaction/evaluateTransaction are node write/eval methods outside the read-only market-API surface. 'Out-of-scope' here means 'out of the Worker's REST surface', not 'unavailable in the stack'.",
  },
] as const;

// The pinned endpoint count from Koios OpenAPI v1.4.0. Bump deliberately when re-pulling the spec so a
// silently-dropped or newly-added Koios endpoint trips the completeness gate in koios-parity.test.ts.
export const KOIOS_ENDPOINT_COUNT = 102;

/** Tally coverage by status. */
export function coverageCounts(eps: readonly KoiosEndpoint[]): Record<Coverage, number> {
  const c: Record<Coverage, number> = { covered: 0, partial: 0, missing: 0, "out-of-scope": 0 };
  for (const e of eps) c[e.status]++;
  return c;
}

/** The backlog Kalxas *could* serve from its current substrate: missing endpoints that are feasible. */
export function feasibleBacklog(eps: readonly KoiosEndpoint[]): readonly KoiosEndpoint[] {
  return eps.filter((e) => e.status === "missing" && e.feasible !== "no");
}
