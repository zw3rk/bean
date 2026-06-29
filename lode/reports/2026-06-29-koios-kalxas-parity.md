---
type: Report
title: "Koios ↔ Kalxas API parity — coverage gap analysis + conformance suite"
---

# Koios ↔ Kalxas API parity — coverage gap analysis + conformance suite

**Date:** 2026-06-29

**Question:** Which Koios API endpoints does Kalxas already cover, which are still missing, and how
do we keep proving parity as it grows?

> **Update (post-implementation, 2026-06-29):** this report is the original gap-analysis *baseline*
> (the 47-served snapshot). After WS-1..WS-4 + ADR-0031/0032 + crediting the **N2C LocalStateQuery**
> surface, the stack serves **75/102** and the feasible backlog is **0**. Current status lives in
> [koios-parity-roadmap.md](../plan/koios-parity-roadmap.md); the numbers below are the starting point.

**Answer in one line:** of Koios's **102** endpoints (OpenAPI v1.4.0), the deployed Worker alone
([sentry-api.kalxas.com](https://sentry-api.kalxas.com)) serves **19** — but the **whole stack serves
47** once you count the bean-index interop servers (Kupo / Ogmios / UtxoRPC / Rich), which already
answer the UTxO / datum / script / asset / tip families the Worker does not. The true remaining backlog
(feasible, served by **no** surface) is **33**, concentrated in pool-registry detail, governance, and
list/enumeration endpoints; the rest need ledger epoch/reward state or are out of product scope. A
machine-checkable conformance suite (`make koios-parity`) pins both scorecards.

> **Two parity targets.** Kalxas is not just the Worker. The bean-index node component ships four
> first-class interop servers, and the product rule is: **if any surface serves a Koios endpoint, the
> stack HAS it — the Worker need not re-implement or proxy it.** The scorecard below therefore credits
> Worker ∪ bean-index. See "Second parity target" further down.

This reconciles three independently-built catalogs (multi-agent research, rule 11):

1. **Kalxas API surface** — every route in `worker.ts` + the ClickHouse schema (`config/sentry-clickhouse/schema.sql`).
2. **Koios surface** — the live OpenAPI spec `api.koios.rest/koiosapi.yaml` v1.4.0 (102 endpoints, 11 categories).
3. **bean-index substrate** — what the indexer actually holds (`QueryIndex`, `LedgerProjection`,
   `AssetAnalytics`, `HandleResolver`), which decides whether a missing endpoint is *feasible*.

> **Framing caveat.** Koios is a *general chain* read API; Kalxas is a *market-intelligence + network
> observatory* product whose roadmap target is **TapTools-plus**, not Koios
> (`lode/plan/kalxas-taptools-plus-roadmap.md`). So "Koios parity" is a
> **useful coverage yardstick**, not a committed product goal — and two Koios endpoints (`/submittx`,
> `/ogmios` write methods) are deliberately **excluded** by the read-only, non-custodial boundary.

## Scorecard

*Worker surface alone — the combined Worker ∪ bean-index stack scorecard is in "Second parity target".*

| Bucket | Count | Meaning |
|---|---:|---|
| ✅ covered | 1 | Kalxas returns substantially the same information. |
| 🟡 partial | 18 | Served, but a different shape / narrower window than Koios. |
| **served (cov+partial)** | **19** | Asserted live against the Worker by the conformance suite. |
| ⬜ missing (feasible backlog) | 59 | Data exists in the indexer; no route yet → tracked TODO. |
| ⬜ missing (not feasible) | 22 | Needs ledger epoch/reward state the indexer does not retain. |
| ⛔ out-of-scope | 2 | Excluded by the read-only product boundary (`/submittx`, `/ogmios`). |
| **Total** | **102** | |

Per-category served / total:

| Category | Served | Notes |
|---|---|---|
| Network | 1 / 8 | `/tip`≈`/v1/chain`; totals/genesis/params/withdrawals need ledger state. |
| Epoch | 0 / 3 | All epoch-boundary aggregates — not indexed. |
| **Block** | **5 / 5** | Strongest category: `/v1/chain`, `/v1/blocks/<hash>`, `/v1/block-contents`. |
| Transactions | 3 / 10 | `/v1/tx-detail`, `/v1/tx/<id>`; UTxO/metadata routes are feasible backlog. |
| Address | 0 / 8 | **All 8 feasible** (bean-index by-address/credential) — biggest quick win. |
| Stake Account | 0 / 13 | Mixed: UTxO/assets/addresses feasible; rewards/stake-history not. |
| Asset | 4 / 13 | `/v1/cnt/*` covers list/info/registry/summary; per-asset utxos/holders/history feasible. |
| Pool | 3 / 16 | `/v1/pools` (block-producers, ticker); params/relays/updates feasible from `pool_dim`. |
| Script | 3 / 7 | `/v1/scripts` covers info/native/plutus lists; datum/redeemer/script-utxos feasible. |
| Governance | 0 / 18 | Anchors + raw proposals/votes feasible; voting-power/committee/delegators not. |
| Ogmios | 0 / 1 | Out of scope (node-protocol passthrough). |

**Reading "feasible":** does Kalxas's data substrate (bean-index projections + sentry ClickHouse)
already hold what the endpoint needs? `yes` = indexed directly (UTxO by address/credential/asset/txin,
asset supply & holders, scripts, datums, tx location, ada-handles). `partial` = some present (current
delegation but not reward history; block-producer counts in a window but not full pool history; tabled
gov proposals & votes but no stake-weighted voting power). `no` = needs ledger epoch-boundary / reward
state or live node LSQ the indexer deliberately does not retain.

## What Kalxas serves *beyond* Koios

Parity is not symmetric — Kalxas exposes a whole **network-observatory + DEX/CNT market** surface Koios
has no equivalent for, and these are the product's actual differentiators:

- **Network observatory:** `/v1/sensors`, `/v1/forks`, `/v1/fork-tree`, `/v1/diffusion`,
  `/v1/propagation` (block-propagation p50/p90/p99 across the capture fleet), `/v1/double-spends`,
  `/v1/validation`, `/v1/tx-validation` (deep dry-run validator accept/reject), `/v1/networks`.
- **Mempool:** `/v1/mempool` (observed-unconfirmed, multi-sensor).
- **DEX market data:** `/v1/dex/coverage|pools|pairs|volume|trades|ohlc|orderbook/fills`.
- **CNT token analytics:** `/v1/cnt/tokens`, `/v1/cnt/token` (supply, holders, CIP-26 registry).
- **Live streaming:** SSE `/v1/stream` (panels / block / reorg / fork events).

## Second parity target: the bean-index interop servers

The Worker is the *market-intelligence* surface. The **`bean-index` node component** (`make node`,
`BeanIndexMain`) additionally serves four standard interop surfaces on their own ports — and between
them they already answer the chain-data families the Worker omits:

| Server | Port | Serves (Koios-relevant) |
|---|---|---|
| **Kupo HTTP** | `--kupo-port 1442` | `/matches[/{pattern}]` (UTxOs by address / payment-cred / stake-cred / policy / asset / output-ref), `/datums/{hash}`, `/scripts/{hash}`, `/metadata/{slot}`, `/checkpoints`, `/health` |
| **Ogmios JSON-RPC + WS** | `--ogmios-port 1337` / `--ogmios-ws-port 1338` | `queryNetwork/tip`, `queryLedgerState/utxo`, `submitTransaction`, `findIntersection`/`nextBlock` (chain-sync firehose) — a read+submit **subset** of Ogmios |
| **UtxoRPC (Connect)** | `--utxorpc-port 50051` | `ReadUtxos` (by ref), `SearchUtxos` (by address/asset/policy), `ReadData` (datum by hash), `ReadTip`, `FetchBlock`, `DumpHistory`, `WatchTx` |
| **Rich entity HTTP** | `--rich-port 1443` | `/address/{addr}`, `/transaction/{txid}`, `/asset/{policy.name}`, `/policy/{policyId}`, `/output/{ix@txid}`, `/handle/{name}`, `/tokens`, `/dex/*` |

These surfaces are themselves tested in the Java module (`KupoHttpServerTest`, `OgmiosServerTest`,
`OgmiosConformanceTest`, `UtxoRpcServerTest`, `UtxoRpcServiceTest`).

**Combined stack scorecard (Worker ∪ bean-index):**

| | Worker alone | **Whole stack** |
|---|---:|---:|
| served (covered + partial) | 19 | **47** |
| └ only via bean-index | — | 28 |
| true backlog (feasible, no surface) | 59 | **33** |
| needs ledger/epoch state, or out-of-scope | 24 | 22 |

Per-category, **stack** served / total: Network 1/8 · Epoch 0/3 · **Block 5/5 ✓** · Transactions 7/10 ·
**Address 7/8** · Stake 5/13 · **Asset 11/13** · Pool 3/16 · **Script 7/7 ✓** · Governance 0/18 ·
**Ogmios 1/1 ✓**.

**What the bean-index servers absorb that the Worker lacked (28 endpoints, the reclassification):**
`utxo_info`/`tx_utxos` (UtxoRPC ReadUtxos), `tx_info`/`block_tx_info`/`tx_status` (Rich `/transaction`),
the whole **Address** family `address_info`/`address_utxos`/`address_outputs`/`credential_utxos`/
`address_txs`/`credential_txs`/`address_assets` (Kupo `/matches` + Rich `/address`), the **stake-account**
UTxO/assets/addresses/txs (Kupo resolves `stake1…` patterns), `policy_asset_list`/`asset_info`/
`asset_utxos`/`asset_addresses`/`asset_nft_address`/`policy_asset_addresses`/`policy_asset_info`/
`asset_summary`/`asset_txs` (Kupo by-policy/asset + Rich `/asset`,`/policy`), `script_info`/`script_utxos`/
`datum_info`/`script_redeemers`/`reference_script_utxos` (Kupo `/scripts`,`/datums`,`/matches`),
`tip` (Ogmios `queryNetwork/tip` — the **real** tip, fuller than the Worker's windowed `/v1/chain`),
`/ogmios` (bean-index **is** an Ogmios server), and `submittx` (node write op, served by the node but
outside the read-only Worker boundary).

**The true remaining backlog (33)** — feasible but served by *no* surface — is concentrated in:
**Pool registry** (`pool_info`/`relays`/`updates`/`registrations`/`retirements`/`delegators`/
`owner-history`), **Governance** (`drep_list`/`info`/`metadata`/`updates`/`votes`, `proposal_*`,
`vote_list`, `committee_votes`), **list/enumeration** (`address_list`, `account_list`,
`tx_metalabels`/`tx_by_metalabel`), **mint history** (`asset_history`, `policy_asset_mints`), and
account update events. Notably the pool/governance data already exists in `LedgerProjection` — it just
has no serving route on any surface yet, so that is the highest-leverage work.

## Coverage matrix (per Koios category)

<!-- Generated from cloud/sentry-api-cf/test/koios-parity-manifest.ts; regenerate if the manifest changes. -->

#### Network

| Koios | Status | Kalxas route | Feasible | Note |
|---|---|---|---|---|
| `/tip` | 🟡 partial | `/v1/chain` | yes | Windowed tip (recent blocks + settle depth K), not Koios's tip shape (epoch_no, abs_slot, block_time). |
| `/era_summaries` | ⬜ missing | `/v1/network/era-summaries` | partial | Era boundaries known to the node, not stored in ClickHouse; would come from bean-index era history. |
| `/genesis` | ⬜ missing | `/v1/network/genesis` | no | Genesis parameters are config, not indexed chain data. |
| `/totals` | ⬜ missing | `/v1/network/totals` | no | Circulating/treasury/reserves/rewards are ledger epoch-boundary accounting. |
| `/param_updates` | ⬜ missing | `/v1/network/param-updates` | no | Param-update proposals require ledger state tracking. |
| `/cli_protocol_params` | ⬜ missing | `/v1/network/protocol-params` | partial | Current params available via bean-index node LSQ; not in ClickHouse. |
| `/reserve_withdrawals` | ⬜ missing | `/v1/network/reserve-withdrawals` | no | Ledger MIR/reward accounting. |
| `/treasury_withdrawals` | ⬜ missing | `/v1/network/treasury-withdrawals` | no | Ledger accounting. |

#### Epoch

| Koios | Status | Kalxas route | Feasible | Note |
|---|---|---|---|---|
| `/epoch_info` | ⬜ missing | `/v1/epoch/info` | no | Per-epoch aggregates are ledger epoch-boundary state. |
| `/epoch_params` | ⬜ missing | `/v1/epoch/params` | partial | Current params via node LSQ; historical per-epoch not indexed. |
| `/epoch_block_protocols` | ⬜ missing | `/v1/epoch/block-protocols` | partial | Derivable from captured headers, but proto version not yet stored. |

#### Block

| Koios | Status | Kalxas route | Feasible | Note |
|---|---|---|---|---|
| `/blocks` | 🟡 partial | `/v1/chain` | yes | Recent windowed block list; not full paginated history. |
| `/block_info` | 🟡 partial | `/v1/blocks/<hash>` | partial | tx_count, body size, diffusion; lacks epoch/leader-vrf/op_cert/parent. |
| `/block_txs` | ✅ covered | `/v1/blocks/<hash>` | yes | `.contents.tx_ids` is the block's tx-hash list. |
| `/block_tx_cbor` | 🟡 partial | `/v1/block-contents` | yes | Raw CBOR at coordinator `/v1/bodies/...`; `/v1/block-contents` decodes it. |
| `/block_tx_info` | 🟡 partial | `/v1/block-contents` | yes | Per-tx in/out/fee/scripts/redeemers (Koios deprecates → tx_info). |

#### Transactions

| Koios | Status | Kalxas route | Feasible | Note |
|---|---|---|---|---|
| `/utxo_info` | ⬜ missing | `/v1/utxo` | yes | bean-index resolves UTxO by output ref (`QueryIndex.getMatch`); no route yet. |
| `/tx_cbor` | 🟡 partial | `/v1/block-contents` | yes | Raw tx CBOR in coordinator bodies; no by-txid CBOR route. |
| `/tx_info` | 🟡 partial | `/v1/tx-detail` | yes | Decodes one tx; keyed by block-hash+tx-index, not txid. |
| `/tx_metadata` | ⬜ missing | `/v1/tx/metadata` | yes | `QueryIndex.metadata`; no route yet. |
| `/tx_metalabels` | ⬜ missing | `/v1/tx/metalabels` | yes | Distinct labels from indexed metadata. |
| `/tx_by_metalabel` | ⬜ missing | `/v1/tx/by-metalabel` | yes | Reverse label→tx hashes. |
| `/submittx` | ⛔ out-of-scope | — | no | **Product boundary**: read-only; never construct/submit txs. |
| `/tx_status` | 🟡 partial | `/v1/tx/<txId>` | yes | Block(s) a tx landed in; confirmation depth derivable. |
| `/tx_outs_epoch` | ⬜ missing | `/v1/tx/outs-epoch` | partial | Derivable but unbounded; needs paging design. |
| `/tx_utxos` | ⬜ missing | `/v1/utxo` | yes | Deprecated alias of utxo_info. |

#### Address — **0/8 served, all feasible (biggest quick win)**

| Koios | Status | Kalxas route | Feasible | Note |
|---|---|---|---|---|
| `/address_list` | ⬜ missing | `/v1/address/list` | partial | Unbounded scan; needs paging. |
| `/address_info` | ⬜ missing | `/v1/address/info` | yes | `QueryIndex.matchesByAddress` (balance + stake + UTxO set). |
| `/address_utxos` | ⬜ missing | `/v1/address/utxos` | yes | by-address with spent filter. |
| `/address_outputs` | ⬜ missing | `/v1/address/outputs` | yes | Outputs created at an address. |
| `/credential_utxos` | ⬜ missing | `/v1/credential/utxos` | yes | `matchesByPaymentCredential`. |
| `/address_txs` | ⬜ missing | `/v1/address/txs` | yes | createdBy/spentBy over the by-address set. |
| `/credential_txs` | ⬜ missing | `/v1/credential/txs` | yes | Keyed by payment credential. |
| `/address_assets` | ⬜ missing | `/v1/address/assets` | yes | MultiAsset aggregate over the by-address set. |

#### Stake Account

| Koios | Status | Kalxas route | Feasible | Note |
|---|---|---|---|---|
| `/account_list` | ⬜ missing | `/v1/account/list` | partial | From delegations + by-stake index; unbounded. |
| `/account_info` | ⬜ missing | `/v1/account/info` | partial | Delegation + UTxO balance yes; rewards need ledger state. |
| `/account_info_cached` | ⬜ missing | `/v1/account/info` | partial | Cached variant; same feasibility. |
| `/account_utxos` | ⬜ missing | `/v1/account/utxos` | yes | `matchesByStakeCredential`. |
| `/account_txs` | ⬜ missing | `/v1/account/txs` | yes | Txs under a stake credential. |
| `/account_rewards` | ⬜ missing | `/v1/account/rewards` | no | Reward history is ledger reward state. |
| `/account_reward_history` | ⬜ missing | `/v1/account/rewards` | no | Successor; same gap. |
| `/account_updates` | ⬜ missing | `/v1/account/updates` | partial | Reg/dereg/deleg from certs; withdrawals need reward state. |
| `/account_update_history` | ⬜ missing | `/v1/account/updates` | partial | Successor; same. |
| `/account_addresses` | ⬜ missing | `/v1/account/addresses` | yes | Addresses sharing a stake credential. |
| `/account_assets` | ⬜ missing | `/v1/account/assets` | yes | Native assets across the stake credential. |
| `/account_history` | ⬜ missing | `/v1/account/stake-history` | no | Active stake per epoch — snapshot state. |
| `/account_stake_history` | ⬜ missing | `/v1/account/stake-history` | no | Successor; same gap. |

#### Asset

| Koios | Status | Kalxas route | Feasible | Note |
|---|---|---|---|---|
| `/asset_list` | 🟡 partial | `/v1/cnt/tokens` | yes | Top tokens; full paginated list derivable from `mintedAssets()`. |
| `/policy_asset_list` | ⬜ missing | `/v1/policy/assets` | yes | `matchesByPolicy`. |
| `/asset_token_registry` | 🟡 partial | `/v1/cnt/token` | yes | `cnt_asset` carries CIP-26 registry fields. |
| `/asset_info` | 🟡 partial | `/v1/cnt/token` | yes | supply/holders/first-mint/fingerprint/metadata; missing mint-tx detail. |
| `/asset_utxos` | ⬜ missing | `/v1/asset/utxos` | yes | `matchesByAsset`. |
| `/asset_history` | ⬜ missing | `/v1/asset/history` | yes | Mint/burn from indexed mints. |
| `/asset_addresses` | ⬜ missing | `/v1/asset/addresses` | yes | `AssetAnalytics.holders`. |
| `/asset_nft_address` | ⬜ missing | `/v1/asset/nft-address` | yes | Single holder of an NFT. |
| `/policy_asset_addresses` | ⬜ missing | `/v1/policy/asset-addresses` | yes | Holders + quantity per asset under a policy. |
| `/policy_asset_info` | ⬜ missing | `/v1/policy/asset-info` | yes | Per-asset info under a policy. |
| `/policy_asset_mints` | ⬜ missing | `/v1/policy/asset-mints` | yes | Mint/burn counts per asset. |
| `/asset_summary` | 🟡 partial | `/v1/cnt/token` | partial | holder_count yes; total-tx/unique-wallet need asset_txs scan. |
| `/asset_txs` | ⬜ missing | `/v1/asset/txs` | yes | Tx hashes touching an asset. |

#### Pool

| Koios | Status | Kalxas route | Feasible | Note |
|---|---|---|---|---|
| `/pool_list` | 🟡 partial | `/v1/pools` | partial | Block-producers (window) + ticker; full registry in `pool_dim` not served as such. |
| `/pool_info` | ⬜ missing | `/v1/pool/info` | partial | `pool_dim`/LedgerProjection hold params; live stake/rewards are ledger state. |
| `/pool_stake_snapshot` | ⬜ missing | `/v1/pool/stake-snapshot` | no | Mark/Set/Go snapshots — epoch-boundary. |
| `/pool_delegators` | ⬜ missing | `/v1/pool/delegators` | partial | Reverse index over delegations; live stake needs reward state. |
| `/pool_delegators_history` | ⬜ missing | `/v1/pool/delegators-history` | no | Per-epoch — snapshots. |
| `/pool_invalid_delegators` | ⬜ missing | `/v1/pool/invalid-delegators` | no | Epoch-boundary computation. |
| `/pool_blocks` | 🟡 partial | `/v1/pools` | partial | Recent-window block counts; full per-epoch history not retained. |
| `/pool_owner_history` | ⬜ missing | `/v1/pool/owner-history` | partial | Owners from certs; historical stake needs epoch state. |
| `/pool_history` | ⬜ missing | `/v1/pool/history` | no | Per-epoch stake/blocks/reward — epoch-boundary. |
| `/pool_updates` | ⬜ missing | `/v1/pool/updates` | partial | Reg/update certs in LedgerProjection / `pool_dim`. |
| `/pool_registrations` | ⬜ missing | `/v1/pool/registrations` | partial | From indexed pool certs. |
| `/pool_retirements` | ⬜ missing | `/v1/pool/retirements` | partial | `pool_dim.retired_epoch`. |
| `/pool_relays` | ⬜ missing | `/v1/pool/relays` | partial | In `pool_dim`/params; no route yet. |
| `/pool_groups` | ⬜ missing | `/v1/pool/groups` | no | Curated off-chain (mainnet-only) dataset. |
| `/pool_metadata` | 🟡 partial | `/v1/pools` | yes | ticker/name from verified `metadata_anchor`; full route not split out. |
| `/pool_calidus_keys` | ⬜ missing | `/v1/pool/calidus-keys` | no | CIP-0088 off-chain registry; not indexed. |

#### Script

| Koios | Status | Kalxas route | Feasible | Note |
|---|---|---|---|---|
| `/script_info` | 🟡 partial | `/v1/scripts` | yes | hash/type/label; bean-index has full script bytes, route doesn't return CBOR yet. |
| `/native_script_list` | 🟡 partial | `/v1/scripts` | yes | Includes native (type field); native-only filtered list not a dedicated route. |
| `/plutus_script_list` | 🟡 partial | `/v1/scripts` | yes | Includes plutus v1/v2/v3; plutus-only filtered list not dedicated. |
| `/script_redeemers` | ⬜ missing | `/v1/script/redeemers` | partial | Redeemers in `Match.spent`; per-tx in `/v1/tx-detail`; no by-hash index. |
| `/reference_script_utxos` | ⬜ missing | `/v1/script/reference-utxos` | yes | `Match` carries reference-script hash. |
| `/script_utxos` | ⬜ missing | `/v1/script/utxos` | yes | UTxOs at a script address; via by-payment-credential. |
| `/datum_info` | ⬜ missing | `/v1/datum` | yes | `QueryIndex.datum` resolves by hash to CBOR. |

#### Governance (CIP-1694)

| Koios | Status | Kalxas route | Feasible | Note |
|---|---|---|---|---|
| `/drep_epoch_summary` | ⬜ missing | `/v1/gov/drep-epoch-summary` | no | Voting-power totals need stake distribution. |
| `/drep_list` | ⬜ missing | `/v1/gov/dreps` | partial | `LedgerProjection.dreps` set; activity/expiry need ledger state. |
| `/drep_info` | ⬜ missing | `/v1/gov/drep-info` | partial | Registration + anchor yes; live voting power no. |
| `/drep_metadata` | ⬜ missing | `/v1/gov/drep-metadata` | partial | `drepAnchors` tracked + archived; route not built. |
| `/drep_updates` | ⬜ missing | `/v1/gov/drep-updates` | partial | From indexed DRep certs. |
| `/drep_history` | ⬜ missing | `/v1/gov/drep-voting-power-history` | no | Deprecated; epoch stake state. |
| `/drep_voting_power_history` | ⬜ missing | `/v1/gov/drep-voting-power-history` | no | Per-epoch DRep power needs stake distribution. |
| `/drep_votes` | ⬜ missing | `/v1/gov/drep-votes` | partial | Raw votes in GovState; no by-DRep index. |
| `/drep_delegators` | ⬜ missing | `/v1/gov/drep-delegators` | no | Delegators + stake need ledger state. |
| `/committee_info` | ⬜ missing | `/v1/gov/committee-info` | no | Committee membership not tracked. |
| `/committee_votes` | ⬜ missing | `/v1/gov/committee-votes` | partial | CC-hot votes in GovState; member mapping not tracked. |
| `/proposal_list` | ⬜ missing | `/v1/gov/proposals` | partial | `tabledProposals` (raw procedures + anchors). |
| `/voter_proposal_list` | ⬜ missing | `/v1/gov/voter-proposals` | partial | From tabled proposals. |
| `/proposal_voting_summary` | ⬜ missing | `/v1/gov/proposal-voting-summary` | partial | Tallies countable; stake-weighted power needs ledger state. |
| `/proposal_votes` | ⬜ missing | `/v1/gov/proposal-votes` | partial | In GovState; no by-proposal index. |
| `/vote_list` | ⬜ missing | `/v1/gov/votes` | partial | Raw votes in `GovState.votes`. |
| `/pool_voting_power_history` | ⬜ missing | `/v1/gov/pool-voting-power-history` | no | Per-epoch pool power needs stake state. |
| `/pool_votes` | ⬜ missing | `/v1/gov/pool-votes` | partial | SPO votes in GovState; no by-pool index. |

#### Ogmios

| Koios | Status | Kalxas route | Feasible | Note |
|---|---|---|---|---|
| `/ogmios` | ⛔ out-of-scope | — | partial | Node-protocol passthrough; bean-index can serve Ogmios directly, but it's not the ClickHouse-backed market API, and submit/evaluate cross the read-only boundary. |

## The conformance suite

The above table is not prose to be maintained by hand — it is generated from a manifest the test-suite
drives:

- **`cloud/sentry-api-cf/test/koios-parity-manifest.ts`** — the single source of truth: all 102 Koios
  endpoints with status, target Kalxas route, feasibility, and (for served ones) a concrete sample
  request. `KOIOS_ENDPOINT_COUNT = 102` is pinned.
- **`cloud/sentry-api-cf/test/koios-parity.test.ts`** — the **Worker** target: completeness gate
  (count pinned, no dup paths, all 11 categories, entries well-formed); **served-route gate** (every
  covered/partial endpoint *invoked against the real Worker* with stubbed ClickHouse, **must 200** —
  the regression guard); **true-stack-backlog TODOs** (feasible endpoints served by *neither* the
  Worker nor a bean-index server); **out-of-substrate/out-of-scope** skips; and the Worker scorecard.
- **`cloud/sentry-api-cf/test/bean-index-parity-manifest.ts`** — the **second target**: each
  bean-index server's real route set + the Koios→server mapping.
- **`cloud/sentry-api-cf/test/koios-parity-stack.test.ts`** — the **combined** target: validates the
  bean-index mapping (every cited route is a real server route; no over-claiming endpoints that need
  ledger state), lists the reclassified endpoints, and pins the combined scorecard (stack served ≥ 47,
  strictly > Worker, true backlog ≤ 34).

Run it:

```bash
make koios-parity                    # offline: Worker + combined-stack scorecards (node --test)
make koios-parity-live               # smoke the Worker's served routes vs DEPLOYED kalxas (KALXAS_BASE=, opt KOIOS_BASE=)
make koios-parity-bean-index-live    # smoke the bean-index surfaces vs a RUNNING node (KUPO_BASE/RICH_BASE/OGMIOS_BASE/UTXORPC_BASE=)
```

Latest run: **85 sub-tests — 28 pass, 0 fail, 33 todo, 24 skip**; Worker live smoke **19/19 ok** against
`sentry-api.kalxas.com` with the Koios oracle reachable (epoch 640).

**Graduating a backlog item (the TDD loop):** serve the endpoint on *any* surface — a Worker route, or
a bean-index server route — then record it (flip the Worker manifest entry, or add a `BEAN_INDEX_COVERAGE`
mapping) → it leaves the TODO backlog and the combined floor ratchets up. The Worker does **not** need a
route for anything a bean-index server already serves.

## Recommended next steps (by leverage)

The UTxO / address / account / asset / script / datum / tip families are **already served** by the
bean-index Kupo / Ogmios / UtxoRPC / Rich servers — they are not work, just not on the Worker. The
**true backlog is 33** feasible endpoints served by *no* surface. Highest leverage:

1. **Pool registry routes** — `pool_info`, `pool_relays`, `pool_updates`, `pool_registrations`,
   `pool_retirements`, `pool_delegators`. The data is **already in `LedgerProjection` / `pool_dim`**;
   this is purely "add a serving route" (Rich HTTP `/pool/{id}` or a Worker `/v1/pool/*`). Biggest
   cluster with data-in-hand.
2. **Governance routes** — `proposal_list`, `vote_list`, `drep_list/info/metadata/updates`,
   `committee_votes`, `proposal_votes`. `LedgerProjection.governance()` already holds tabled proposals,
   votes, and DRep/anchor sets; again just unexposed. (Stake-weighted voting power, `drep_delegators`,
   `committee_info` stay out — they need ledger stake state.)
3. **Mint history** — `asset_history`, `policy_asset_mints` from the indexed `ApplyMint` mutations.
4. **List/enumeration + paging** — `address_list`, `account_list`, `tx_metalabels`/`tx_by_metalabel`,
   `account_updates`. Mostly unbounded scans that need a paging design first.

The **22 not-feasible** endpoints (rewards, totals, epoch params, stake snapshots, pool history,
committee membership, voting power) all need ledger epoch-boundary / reward state the indexer
deliberately drops ([ADR-0011](../decisions/0011-bean-index-component.md)). Serving those means either
extending the Ogmios bridge with the `queryLedgerState` methods bean already has state for (protocol
params, stake pools, stake distribution) or persisting epoch-boundary snapshots — a separate decision,
not a routing gap.

## Sources

- Worker API: `cloud/sentry-api-cf/src/worker.ts`, `config/sentry-clickhouse/schema.sql`.
- bean-index interop servers: `bean-index/src/main/java/com/zw3rk/bean/index/http/{KupoHttpServer,OgmiosServer,OgmiosRpc,RichHttpServer}.java`, `…/utxorpc/{UtxoRpcServer,UtxoRpcService}.java`; wired in `BeanIndexMain`.
- Koios spec: `api.koios.rest/koiosapi.yaml` v1.4.0.
- Substrate: `bean-index/src/main/java/com/zw3rk/bean/index/{QueryIndex,LedgerProjection,AssetAnalytics,HandleResolver}.java`.
- Conformance: `cloud/sentry-api-cf/test/koios-parity*.ts` (`make koios-parity`).
- Product boundary: `lode/plan/kalxas-taptools-plus-roadmap.md`; public baseline:
  `lode/reports/2026-06-27-kalxas-market-api-baseline.md` (companion DEX/TapTools docs, tracked separately).
- Parity execution plan: [koios-parity-roadmap.md](../plan/koios-parity-roadmap.md).
