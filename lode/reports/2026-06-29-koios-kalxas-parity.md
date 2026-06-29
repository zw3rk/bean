---
type: Report
title: "Koios ↔ Kalxas API parity — coverage gap analysis + conformance suite"
---

# Koios ↔ Kalxas API parity — coverage gap analysis + conformance suite

**Date:** 2026-06-29

**Question:** Which Koios API endpoints does Kalxas already cover, which are still missing, and how
do we keep proving parity as it grows?

**Answer in one line:** of Koios's **102** endpoints (OpenAPI v1.4.0), Kalxas's deployed Worker
([sentry-api.kalxas.com](https://sentry-api.kalxas.com), `cloud/sentry-api-cf/src/worker.ts`) **serves
19** (1 full + 18 shape-different), another **59 are implementable** from the indexer's existing data
but not yet routed, and **24 are out of substrate or out of product scope**. A machine-checkable
conformance suite (`make koios-parity`) pins this and turns each implementable gap into a tracked TODO.

This reconciles three independently-built catalogs (multi-agent research, rule 11):

1. **Kalxas API surface** — every route in `worker.ts` + the ClickHouse schema (`config/sentry-clickhouse/schema.sql`).
2. **Koios surface** — the live OpenAPI spec `api.koios.rest/koiosapi.yaml` v1.4.0 (102 endpoints, 11 categories).
3. **bean-index substrate** — what the indexer actually holds (`QueryIndex`, `LedgerProjection`,
   `AssetAnalytics`, `HandleResolver`), which decides whether a missing endpoint is *feasible*.

> **Framing caveat.** Koios is a *general chain* read API; Kalxas is a *market-intelligence + network
> observatory* product whose roadmap target is **TapTools-plus**, not Koios
> ([kalxas-taptools-plus-roadmap.md](../plan/kalxas-taptools-plus-roadmap.md)). So "Koios parity" is a
> **useful coverage yardstick**, not a committed product goal — and two Koios endpoints (`/submittx`,
> `/ogmios` write methods) are deliberately **excluded** by the read-only, non-custodial boundary.

## Scorecard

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
- **`cloud/sentry-api-cf/test/koios-parity.test.ts`** — five gates, all driven off the manifest:
  1. **Completeness** — count pinned, no duplicate paths, all 11 categories present, every entry
     well-formed (served ⇒ has a sample; missing ⇒ has a proposed target route).
  2. **Served-route gate** — every covered/partial endpoint is *invoked against the real Worker*
     (stubbed ClickHouse) and **must 200**. This is the regression guard: break a parity route → CI red.
  3. **Backlog (TODO)** — every feasible-but-unrouted endpoint is a `node:test` `todo` asserting its
     target route is wired (not 404). Fails today (non-blocking); implement the route → it goes green.
  4. **Out-of-substrate / out-of-scope** — `skip` with the reason, so the gap is documented.
  5. **Scorecard** — prints the table above and pins regression floors (served ≥ 19).

Run it:

```bash
make koios-parity        # offline conformance + scorecard (node --test, no Cloudflare)
make koios-parity-live   # smoke the 19 served routes vs DEPLOYED kalxas (KALXAS_BASE=, opt KOIOS_BASE=)
```

Latest run: **107 sub-tests — 24 pass, 0 fail, 59 todo, 24 skip**; live smoke **19/19 ok** against
`sentry-api.kalxas.com` with the Koios oracle reachable (epoch 640).

**Graduating a backlog item (the TDD loop):** implement the route in `worker.ts` → flip its manifest
entry from `missing` to `covered`/`partial` and add a `sample` → it moves out of the TODO list into the
served-route gate and must now stay green. The scorecard floor ratchets up.

## Recommended next steps (by leverage)

The **59 feasible-but-missing** endpoints are the real backlog. Highest-leverage clusters, all
buildable on the *existing* indexer with no new ledger state:

1. **Address family (8/8 feasible)** — `address_info/utxos/txs/assets` + `credential_*`. One
   by-address/by-credential read model unlocks the most endpoints per unit work, and underpins the
   roadmap's wallet-profiler (M5).
2. **Asset detail (per-asset utxos/holders/history/addresses)** — `AssetAnalytics` already computes
   holders & supply; expose them. Feeds the token-page holders/distribution work (M4).
3. **UTxO + datum + script detail** — `/v1/utxo`, `/v1/datum`, script-utxos/redeemers. Small, pure
   lookups already in `QueryIndex`.
4. **Pool detail from `pool_dim`** — `pool_info/relays/updates/registrations/retirements`. Params are
   already projected; this is mostly SQL + a route.
5. **Governance raw surface** — `proposal_list`, `vote_list`, `drep_list/info/metadata` from
   `LedgerProjection.governance()`. Voting-power/committee/delegators stay out (need stake state).

The **22 not-feasible** endpoints (rewards, totals, epoch params, stake snapshots, pool history,
committee, voting power) all need ledger epoch-boundary / reward state the indexer deliberately drops
([ADR-0011](../decisions/0011-bean-index-component.md)). Serving those would mean either a node LSQ
passthrough or persisting epoch-boundary snapshots — a separate decision, not a routing gap.

## Sources

- Kalxas API: `cloud/sentry-api-cf/src/worker.ts`, `config/sentry-clickhouse/schema.sql`.
- Koios spec: `api.koios.rest/koiosapi.yaml` v1.4.0.
- Substrate: `bean-index/src/main/java/com/zw3rk/bean/index/{QueryIndex,LedgerProjection,AssetAnalytics,HandleResolver}.java`.
- Product boundary: [kalxas-taptools-plus-roadmap.md](../plan/kalxas-taptools-plus-roadmap.md);
  public baseline [2026-06-27-kalxas-market-api-baseline.md](2026-06-27-kalxas-market-api-baseline.md).
