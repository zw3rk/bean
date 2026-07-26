---
type: Plan
title: "Kalxas TapTools-plus comprehensive roadmap"
---

# Kalxas TapTools-plus comprehensive roadmap

**Status:** Draft comprehensive roadmap, source-grounded and critically reviewed.

**Date:** 2026-06-27

**Companion research:** [taptools-plus-kalxas-comparison.md](../research/dex/taptools-plus-kalxas-comparison.md).

## Goal

Move Kalxas from the current CNT plus Minswap/SundaeSwap public-row market-intelligence foundation to a
TapTools-plus read-only Cardano market-data product:

- Cover the TapTools-style token, DEX, NFT, wallet-profiler, portfolio, money-flow, hot-wallet,
  lending/borrowing, and API feature surface where it is appropriate for Kalxas.
- Add more rigor than TapTools exposed publicly: row-level provenance, decoder versioning,
  confidence labels, finalized-vs-pending separation, reproducible backfill evidence, public
  coverage health, and source drilldowns.
- Preserve the product boundary: Kalxas must remain non-custodial, must not become a DEX, must not
  trade user assets on their behalf, and must not become a proper wallet.

## Non-negotiable boundaries

Kalxas may:

- Display read-only prices, pools, trades, liquidity, token metadata, NFT facts, lending facts,
  wallet balances, wallet activity, estimated PnL, watchlists, and alerts.
- Let users paste or save public addresses, stake credentials, policy IDs, asset IDs, transaction
  IDs, wallet labels, and watchlist preferences.
- Link out to third-party wallets, DEXs, explorers, marketplaces, or lending protocols as external
  destinations.
- Show non-executable pool comparisons, depth, slippage estimates, and price-impact context as data,
  if clearly labeled read-only and not coupled to signing/submission.

Kalxas must not:

- Store seed phrases, private keys, signing keys, root keys, account keys, or encrypted wallet
  secrets for the market-intelligence product.
- Construct, sign, submit, batch, route, or optimize transactions for users.
- Return unsigned transaction CBOR, prefilled execution payloads, wallet-connector write requests,
  aggregator execution quotes, or any API shape designed to be submitted by a wallet.
- Custody assets, hold assets, intermediate swaps, or act as a trade counterparty.
- Offer order buttons, auto-trading, copy-trading, portfolio rebalancing, liquidation bots, or
  "execute best route" flows.
- Depend on `bean-wallet` secret storage for public market intelligence. `bean-wallet` has a
  separate vault that stores secrets; Kalxas analytics should remain watch-only and separate.
- Conflate confirmed data with mempool/pending data. Pending rows are signals, not settled facts.
- Present risk/fraud labels as absolute truth without evidence, confidence, and review paths.

## Source grounding

TapTools capability sources:

- Official GitBook root and feature index:
  <https://taptools.gitbook.io/taptools> and
  <https://taptools.gitbook.io/taptools/llms.txt>.
- Token and NFT charts:
  <https://taptools.gitbook.io/taptools/free-features/charts/tokens> and
  <https://taptools.gitbook.io/taptools/free-features/charts/nfts>.
- Portfolio and market overview:
  <https://taptools.gitbook.io/taptools/free-features/portfolio> and
  <https://taptools.gitbook.io/taptools/free-features/market-overview>.
- Global trades, holders, returns, borrowing:
  <https://taptools.gitbook.io/taptools/free-features/global-trades>,
  <https://taptools.gitbook.io/taptools/holders>,
  <https://taptools.gitbook.io/taptools/returns>,
  <https://taptools.gitbook.io/taptools/borrowing>.
- Wallet profiler, associated wallets, trade history, wallet watchlist:
  <https://taptools.gitbook.io/taptools/pro-features/wallet-profiler>,
  <https://taptools.gitbook.io/taptools/pro-features/wallet-profiler/overview>,
  <https://taptools.gitbook.io/taptools/pro-features/wallet-profiler/portfolio>,
  <https://taptools.gitbook.io/taptools/pro-features/wallet-profiler/associated-wallets>,
  <https://taptools.gitbook.io/taptools/pro-features/wallet-profiler/trade-history>,
  <https://taptools.gitbook.io/taptools/pro-features/wallet-watchlist>.
- Money flow and hot wallets:
  <https://taptools.gitbook.io/taptools/pro-features/money-flow> and
  <https://taptools.gitbook.io/taptools/pro-features/hot-wallets>.
- Token Pro and NFT Pro pages:
  <https://taptools.gitbook.io/taptools/pro-features/tokens/volume-profiler>,
  <https://taptools.gitbook.io/taptools/pro-features/tokens/distribution>,
  <https://taptools.gitbook.io/taptools/pro-features/tokens/profit-leaderboard>,
  <https://taptools.gitbook.io/taptools/pro-features/tokens/transfers>,
  <https://taptools.gitbook.io/taptools/pro-features/tokens/liquidity>,
  <https://taptools.gitbook.io/taptools/pro-features/nfts/overview>,
  <https://taptools.gitbook.io/taptools/pro-features/nfts/listings>,
  <https://taptools.gitbook.io/taptools/pro-features/nfts/traits>.
- Wallet fraud detection and Open API:
  <https://taptools.gitbook.io/taptools/free-features/wallet-fraud-detection> and
  <https://taptools.gitbook.io/taptools/taptools-open-api>.
- FAQ thresholds and API-tier notes:
  <https://taptools.gitbook.io/taptools/faq>.

Kalxas/codebase sources:

- Comparison and source map:
  [taptools-plus-kalxas-comparison.md](../research/dex/taptools-plus-kalxas-comparison.md).
- Index substrate:
  [bean-index-from-genesis.md](bean-index-from-genesis.md),
  [0011-bean-index-component.md](../decisions/0011-bean-index-component.md),
  [0030-analytics-index-lsm.md](../decisions/0030-analytics-index-lsm.md),
  [QueryIndex.java](../../bean-index/src/main/java/com/zw3rk/bean/index/QueryIndex.java),
  [InMemoryIndex.java](../../bean-index/src/main/java/com/zw3rk/bean/index/InMemoryIndex.java),
  [LayeredLsmIndex.java](../../bean-index/src/main/java/com/zw3rk/bean/index/LayeredLsmIndex.java).
- DEX/CNT analytics:
  [0028-dex-cnt-analytics-architecture.md](../decisions/0028-dex-cnt-analytics-architecture.md),
  [bean-cnt-dex-analytics.md](bean-cnt-dex-analytics.md),
  [schema.sql](../../config/sentry-clickhouse/schema.sql),
  [worker.ts](../../cloud/sentry-api-cf/src/worker.ts),
  [panels.ts](../../cloud/sentry-api-cf/src/panels.ts),
  [Dex.java](../../dex-pending/src/main/java/com/zw3rk/bean/dex/pending/Dex.java),
  [DexRegistry.java](../../bean-index/src/main/java/com/zw3rk/bean/index/dex/DexRegistry.java),
  [DexTradeTracker.java](../../bean-index/src/main/java/com/zw3rk/bean/index/dex/DexTradeTracker.java),
  [DexCntEnricher.java](../../bean-index/src/main/java/com/zw3rk/bean/index/dex/DexCntEnricher.java).
- CNT metadata:
  [AssetAnalytics.java](../../bean-index/src/main/java/com/zw3rk/bean/index/AssetAnalytics.java),
  [CntAssetRows.java](../../bean-index/src/main/java/com/zw3rk/bean/index/cnt/CntAssetRows.java),
  [Cip25.java](../../bean-index/src/main/java/com/zw3rk/bean/index/cnt/Cip25.java),
  [Cip68.java](../../bean-index/src/main/java/com/zw3rk/bean/index/cnt/Cip68.java),
  [Cip26Registry.java](../../bean-index/src/main/java/com/zw3rk/bean/index/cnt/Cip26Registry.java).
- SundaeSwap V3 public/backfill state:
  [sundaeswap.md](../research/dex/sundaeswap.md) and
  [sundae-v3-backfill.md](../runbooks/sundae-v3-backfill.md).
- NFT and mempool primitives:
  [NftMarketplace.java](../../bean-index/src/main/java/com/zw3rk/bean/index/defi/NftMarketplace.java),
  [PendingOrderDetector.java](../../dex-pending/src/main/java/com/zw3rk/bean/dex/pending/PendingOrderDetector.java),
  [PendingOrders.java](../../dex-pending/src/main/java/com/zw3rk/bean/dex/pending/PendingOrders.java),
  [PendingDexOrderPushSink.java](../../sentry-ingest/src/main/java/com/zw3rk/bean/sentry/ingest/PendingDexOrderPushSink.java),
  [LocalTxMonitorClient.java](../../network-protocols/src/main/java/com/zw3rk/bean/network/protocols/localtxmonitor/LocalTxMonitorClient.java),
  [chain-hub-do.ts](../../cloud/sentry-api-cf/src/chain-hub-do.ts).
- Wallet boundary:
  [WalletVault.java](../../bean-wallet/src/main/java/com/zw3rk/bean/wallet/vault/WalletVault.java).

## 2026-06-27 Public Baseline (Historical)

Live checks on 2026-06-27:

- `https://sentry-api.kalxas.com/v1/dex/coverage?network=mainnet` reported public DEX coverage as
  `MINSWAP_V1` and `MINSWAP_V2`.
- `/v1/dex/pools?network=mainnet` returned 200 rows.
- `/v1/dex/volume?network=mainnet` returned 100 rows.
- `/v1/cnt/tokens?network=mainnet` returned 100 rows with HOSKY enriched by ticker/name.
- Pair-scoped `/v1/dex/trades` and `/v1/dex/ohlc` returned rows for the current top pair.
- `/v1/mempool?network=mainnet` returned zero rows during the check.

This baseline predates the later SundaeSwap V3 and WingRiders V2 backfill/load/deploy evidence.
Current alpha public rows are `MINSWAP_V1`, `MINSWAP_V2`, `SUNDAESWAP_V3`, and WingRiders V2
constant-product rows; WingRiders stableswap and unproven variants are not claimed.

Every milestone below must distinguish local code, backfilled data, public API, and public UI. A
feature is not public unless the public route evidence and deployment evidence are attached.

The reproducible command/output baseline for these checks is archived in
[2026-06-27-kalxas-market-api-baseline.md](../reports/2026-06-27-kalxas-market-api-baseline.md).
That report also records that `/v1/health` did not expose a Worker version at the time; current
deployment evidence should use `/v1/status` Worker metadata, and M10 keeps versioned API status as a
product requirement.

## Official TapTools inventory disposition

This table follows the official TapTools GitBook feature index and classifies each entry for
Kalxas. "Core" means needed for TapTools-plus parity, "later" means useful but not on the critical
path, "adapt" means implement only the read-only/non-custodial interpretation, and "out" means out
of Kalxas market-intelligence scope.

| Official TapTools index entry | Kalxas disposition | Milestone / note |
|---|---|---|
| TapTools root / feature catalog | Core | M0 source inventory. |
| Integrations | Core as protocol coverage catalog | M1/M2/M7/M8 coverage health and protocol registry. |
| FAQ | Core as methodology/threshold source | M0/M3/M10; do not copy thresholds blindly. |
| Update Info / Boost | Later/adapt | Curation workflow and optional visibility metadata in M12; paid boosting is not required for parity. |
| Boost FAQ | Later/adapt | Same as Update Info / Boost. |
| TapTax | Out for this roadmap | Tax product is not market-intelligence parity; PnL must state non-tax status. |
| TapTools Open API | Core | M10 OpenAPI, versioning, usage limits, examples. |
| Advertise with TapTools | Out/later business | Not required for analytics parity. |
| Homepage | Core product surface | M4 market terminal entry; not a marketing landing page. |
| Top Boosted / Recently Updated | Later/adapt | Metadata curation/recent-update feed in M12; boosting optional. |
| Homepage Tokens | Core | M3/M4 token screener and rankings. |
| Homepage NFTs | Core after NFT facts | M7 NFT collection rankings. |
| Trending | Core | M3/M4, then M7 for NFTs. |
| Market Cap List | Core | M3/M4 with supply-source disclosure. |
| Gainers | Core | M3/M4 with liquidity and wash filters. |
| New Pairs | Core | M3/M4 from DEX pool facts. |
| Favorites | Adapt | Watchlists in M5/M9; public addresses/assets only, no wallet secret link. |
| Charts | Core | M3/M4 tokens, M7 NFTs. |
| Token Charts | Core | M3/M4. |
| NFT Charts | Core after NFT facts | M7. |
| Portfolio | Adapt | Watch-only portfolio in M5; NFT/lending slices after M7/M8. |
| Market Overview | Core | M4 tokens, M7 NFTs, M8 lending. |
| Market Overview Tokens | Core | M4. |
| Market Overview NFTs | Core after NFT facts | M7. |
| Market Overview Lending | Core after lending facts | M8. |
| News | Later/out | Not on-chain market-data core; revisit only after M12. |
| Wallet Fraud Detection | Adapt, high-risk | M6 risk signals, evidence and governance first. |
| Multichart | Later | Product UI convenience after M4 chart APIs stabilize. |
| Global Trades | Core | M2/M9 confirmed global trade feed and pending overlay. |
| X Feed | Later/out | Social feed is not on-chain market-data core. |
| Top Traders | Core | M4 volume ranking, M6 PnL leaderboard. |
| Holders | Core | M4 holder tables/distribution/seniority. |
| Returns % | Core | M3/M4 weekly/monthly/quarterly returns. |
| Borrowing | Core after lending facts | M8. |
| Snek.Fun | Later protocol-specific | Treat as launchpad/protocol adapter after M2/M4, if still active and source-researched. |
| Swaps | Out as execution, adapt as data only | No swap execution. Read-only pool/depth/price-impact context only. |
| Cardano Onboarding Platform | Out/later | Not required for market-intelligence parity. |
| TapTools Pro FAQ | Later | Inform entitlement/docs only if Kalxas adds paid API tiers. |
| Tappy03 / Tappy03 FAQ | Out | TapTools subscription NFT mechanics are not Kalxas analytics. |
| Wallet Profiler | Adapt | Watch-only wallet intelligence in M5/M6. |
| Wallet Profiler Overview | Adapt | M5 DEX/token-only first. |
| Wallet Profiler Portfolio | Adapt | M5; NFT/lending slices after M7/M8. |
| Associated Wallets | Adapt, conservative | M5 confidence-scored edges only. |
| Trade History | Adapt | M5 DEX/token/LP first; NFT after M7. |
| Mint History | Later/adapt | M7 NFT wallet history and token mint events. |
| Loan History | Core after lending facts | M8 and post-M8 wallet integration. |
| Ownership History | Later/adapt | M5 token ownership, M7 NFT ownership. |
| Money Flow | Core | M6. |
| Dashboard | Core product aggregation | M4/M6/M7/M8 as surfaces mature. |
| Hot Wallets | Core | M6. |
| Top Volume Traders | Core | M4/M6. |
| Total ADA | Core/adapt | M5/M6 wallet value rankings with confidence and privacy caveats. |
| Token Transactions | Core | M4 transfers and M6 hot-wallet tables. |
| NFT Transactions | Core after NFT facts | M7. |
| Wallet Watchlist | Adapt | M5/M9 watch-only public address lists and alerts. |
| Pro Tokens | Core | M4/M6. |
| Volume Profiler | Core | M4. |
| Distribution | Core | M4. |
| Profit Leaderboard | Core | M6, after M5 PnL methodology. |
| Transfers | Core | M4. |
| Staking | Later/adapt | Token staking facts require protocol adapters; add `token_staking_event_fact` after M2/M4 or as part of M6 money-flow where source-researched. |
| Liquidity | Core | M2/M4. |
| Pro NFTs | Core after NFT facts | M7. |
| NFT Overview | Core after NFT facts | M7. |
| NFT Listings | Core after NFT facts | M7. |
| NFT Traits | Core after NFT facts | M7. |

## Target capability map

| TapTools-style capability | Kalxas target | Current state | Primary milestones |
|---|---|---|---|
| Token charts and token pages | Price, OHLCV, trades, volume, liquidity, holders, market cap, returns, source drilldowns. | Partial DEX/CNT routes and observatory panels. | M1-M4 |
| Market overview and screeners | Tokens, NFTs, lending, gainers, new pairs, trending, large trades, filters. | Partial DEX volume and CNT leaderboards. | M3-M4, M7-M8 |
| Global trades | Confirmed all-DEX trade feed plus pending overlay. | Pair-scoped confirmed trades; pending path partial. | M2, M9 |
| DEX liquidity | Pool states, liquidity distribution, add/remove/zap events, LP holders, netflow. | Pool state exists; liquidity events absent. | M2 |
| Holders/distribution | Top holders, holder buckets, holder history, seniority. | Holder counts exist. | M4 |
| Volume profiler | Wallet-value bands, weekly DEX volume, top traders, trade history filters. | Not productized. | M4-M6 |
| Profit leaderboard | Realized/unrealized PnL, ROI, top traders, average buy/sell. | Missing. | M5-M6 |
| Portfolio / wallet profiler | Watch-only holdings, history, PnL, associated wallets, activity heatmap, LP/debt/loan views. | Address/UTxO query primitives exist; wallet entity model is missing. | M5, M8 |
| Wallet watchlist | User-saved public address lists and alerts. | Missing. | M5, M9 |
| Money flow / hot wallets | Netflow by wallet size, top inflow/outflow, notable wallets, large txs. | Missing. | M6 |
| Risk/fraud detection | Evidence-backed risk signals and reviewable labels. | Missing. | M6 |
| Token staking | Token staking flows/supply where protocols expose decodable staking positions. | Missing. | Later M6 adapter slice after source research. |
| NFT analytics | Collection pages, listings, floors, depth, sales, traits, rarity, wallet NFT history. | CIP metadata and jpg.store floor helper only. | M7 |
| Lending/borrowing | Market overview, loan health, top borrowers, loan history, debt/loan portfolio views. | Missing. | M8 |
| Open API | OpenAPI, versioning, keys/rate limits, status/freshness, examples, SDK-friendly contracts. | Public routes exist; API product not complete. | M10 |
| Plus features | Row lineage, confidence, decoder status, reproducible evidence, finalized/pending labels. | Partial lineage in sentry events, not complete in market rows. | M1, M11 |
| Swaps/trading | Explicitly excluded from Kalxas execution scope. | No Kalxas trading execution. | Boundary gate in every milestone |

## Canonical data model direction

Do not build product pages directly from protocol-specific rows. Add canonical, versioned facts and
read models. The existing tables can stay as compatibility inputs while new tables/views become the
product contracts.

Every new market fact should carry:

- `network`
- `slot_no`
- `block_hash`
- `block_no`
- `tx_id`
- `tx_index` or event index where available
- `output_ref` or consumed output ref where relevant
- `protocol`
- `protocol_version`
- `decoder_id`
- `decoder_version`
- `decoder_commit` or source revision
- `decoder_run_id`
- `source_kind` such as `confirmed_block`, `mempool`, `manual_registry`, `external_oracle`
- `source_ref` such as tx/output/datum hash/API doc hash
- `confidence` as a bounded enum or numeric score
- `confidence_reason`
- `finality_state` such as `pending`, `volatile_confirmed`, `finalized`
- `ingested_at`
- `updated_at`

Canonical tables or materialized views to add:

- `dex_protocol_dim`: protocol identity, version, scripts, policies, contract sources, active ranges.
- `dex_pool_dim`: stable pool identity, assets, LP token, fee model, protocol, first/last seen.
- `dex_pool_state_fact`: point-in-time reserves, fees, LP supply, TVL inputs, finalized state.
- `dex_trade_fact`: exact order-level and aggregate swap facts, with gross/net amounts and payout.
- `dex_liquidity_event_fact`: add, remove, zap, donation, fee withdrawal, pool init, pool close.
- `dex_candle_fact`: durable OHLCV by token/pair/pool/interval and methodology.
- `asset_price_tick`: canonical ADA-denominated token price by source, with confidence.
- `asset_market_snapshot`: market cap, FDV, liquidity, volume, returns, holder metrics.
- `asset_holder_snapshot`: top holders, buckets, concentration, seniority, holder count history.
- `asset_transfer_fact`: non-DEX token transfers with sender/receiver attribution confidence.
- `token_staking_event_fact`: token stake, unstake, reward, and position-change facts for protocols
  with source-researched staking contracts.
- `token_staking_position_snapshot`: point-in-time token staking balances where decodable.
- `wallet_entity_dim`: read-only wallet entity keyed by stake credential/address cluster, not secrets.
- `wallet_address_edge`: address/stake/payment-credential edges with method and confidence.
- `wallet_balance_snapshot`: token/NFT/LP/ADA balances by wallet entity at points in time.
- `wallet_trade_fact`: wallet-attributed DEX/NFT/LP/lending events.
- `wallet_pnl_lot_fact`: cost-basis lots and realized/unrealized PnL under an explicit method.
- `nft_collection_dim`: policy/collection mapping, collection metadata, royalty policy, curation state.
- `nft_asset_dim`: NFT metadata, traits, rarity inputs, collection membership.
- `nft_listing_event_fact`: listing, relist, cancel, buy/accept, offer, bid, expiration.
- `nft_sale_fact`: sale price, marketplace, buyer/seller attribution, royalties/fees where known.
- `nft_floor_depth_snapshot`: floor, depth to price levels, listings count, collection liquidity.
- `lending_protocol_dim`: lending protocol scripts, markets, datums, oracle dependencies.
- `loan_event_fact`: borrow, repay, collateral add/remove, liquidation, close, refinance.
- `loan_position_snapshot`: debt, collateral, health factor, interest, due date where protocol-defined.
- `money_flow_aggregate`: inflow/outflow by token/NFT/staking/liquidity/wallet class/timeframe.
- `risk_signal_fact`: explainable signals, source refs, confidence, expiry, review state.
- `api_usage_fact`: key, route, status, latency, quota bucket if/when API keys are introduced.

## Milestone quality framework

Each milestone has local implementation steps and quality gates. A milestone is complete only when
all relevant gates pass.

Universal gates:

- **Boundary gate:** No secret handling, signing, submission, custody, trade execution, or wallet
  vault dependency is introduced into Kalxas market intelligence.
- **Source gate:** Every protocol decoder or external-data dependency has primary source references
  recorded in lode, or is explicitly marked provisional.
- **Schema gate:** New tables/views are documented, additive or migrated safely, and versioned.
- **Provenance gate:** Public rows expose enough metadata to identify source block/tx/protocol/decoder.
- **Golden-vector gate:** Decoders have positive fixtures from real on-chain data and negative
  malformed/spoof fixtures.
- **Backfill gate:** Backfills have run IDs, row counts, duplicate checks, and restart/idempotence
  proof.
- **Differential gate:** High-value metrics are checked against at least one independent source or
  hand-computed fixture, with mismatch thresholds recorded.
- **API gate:** Routes have contract tests, error-shape tests, parameter validation, and examples.
- **UI gate:** Public UI renders the data with empty/error/loading states and no misleading labels.
- **Freshness gate:** Each public metric states freshness, finality, and whether it is confirmed or
  pending.
- **Docs gate:** lode docs, runbooks, and public route evidence are updated before completion.
- **Ops gate:** Observability, rollback plan, and on-call failure modes are recorded.

## Milestone 0 - Scope, inventory, and guardrails

**Objective:** Freeze the product interpretation of TapTools-plus for Kalxas and make the
non-custodial boundary enforceable before feature work expands.

Implementation steps:

- Record this comparison and roadmap in lode.
- Build a living TapTools capability inventory from official docs, including the full GitBook index
  disposition table in this plan.
- Build a Kalxas route/code inventory: `bean-index`, ClickHouse schema, Worker routes, observatory UI,
  DEX/CNT plan, Sundae V3 work, mempool stream, NFT helper, wallet vault boundary.
- Add an explicit "not a DEX, not a wallet" section to the relevant product docs and future public API
  docs.
- Define public wording for read-only portfolio, wallet profiler, and watchlist features.
- Define product terms for `confirmed`, `pending`, `volatile`, `finalized`, `estimated`,
  `confidence`, `decoder coverage`, and `curated`.
- Define what counts as "public live": production data rows, public route, route tests, UI render
  where applicable, and archived evidence.

Quality gates:

- The scope doc links to official TapTools docs and current Kalxas code/lode sources.
- The roadmap explicitly excludes swaps/trading and wallet-secret handling.
- A live public baseline is recorded for DEX coverage, pools, volume, CNT tokens, trades, OHLC, and
  mempool rows.
- `make docs` and `make docs-check` pass after the lode changes.

## Milestone 1 - Data contracts, provenance, and decoder discipline

**Objective:** Establish the fact model and quality framework that every TapTools-plus feature will
use, before broadening product surfaces.

Implementation steps:

- Draft an ADR for canonical market facts and provenance columns.
- Add decoder identity/version contracts for DEX, NFT marketplace, and lending adapters.
- Add `run_id`/source revision emission to backfill/export paths.
- Add `confidence` and `confidence_reason` conventions for facts that involve heuristics.
- Add `finality_state` to market rows and keep mempool/pending rows separate from confirmed facts.
- Add source-lineage fields to DEX rows: block, tx, consumed output, pool output, datum hash, order
  ref, protocol id, decoder version.
- Add a minimal public lineage drilldown contract for the first token release: every public price,
  trade, liquidity, holder, and transfer row must link to either a source fact or a documented
  aggregate input set.
- Add coverage-health rows early for DEX/CNT routes: protocol set, last decoded slot, last public
  sample, row counts, stale-state, and known unsupported cases.
- Add migration scripts for additive ClickHouse changes and compatibility views for existing
  `dex_pool_state`, `dex_swap`, `cnt_asset`, and `dex_volume_daily` consumers.
- Generalize the existing golden-vector discipline into a reusable protocol-decoder harness.
- Add run-manifest artifacts for every production backfill.
- Add a route-evidence script that captures coverage, counts, sample rows, label quality, and Worker
  version once the public status route exposes one.

Quality gates:

- Existing public routes remain backward compatible or have explicit versioned replacements.
- No new market fact can be inserted without network, slot, block/tx source, decoder id/version, and
  finality state.
- Rollback tests prove volatile confirmed rows can be corrected or marked stale.
- Golden fixtures include malformed datum, wrong script/policy, wrong asset count, duplicate event,
  and missing datum cases.
- Backfill rerun is idempotent on a staging table before production promotion.
- Public evidence differentiates "local decoder exists", "backfilled rows exist", and "public route
  serves rows".
- The M4 token terminal can expose minimal source drilldowns and coverage health without waiting for
  the richer M11 reproducibility program.

## Milestone 2 - DEX core breadth and liquidity facts

**Objective:** Cover TapTools-style token trade/liquidity facts across major Cardano DEX protocols
without executing trades.

Implementation steps:

- Keep the current alpha public DEX set healthy: Minswap V1/V2, SundaeSwap V3, and WingRiders V2
  constant-product rows must retain ClickHouse load evidence, Worker routes, observatory labels,
  public `/v1/dex/coverage`, and archived route evidence.
- Prioritize subsequent DEX adapters by current public Cardano volume, but require fresh primary
  contract/source research before implementation. Existing backlog names MuesliSwap, GeniusYield,
  Splash/Spectrum, VyFinance, and Danogo/Dano Finance.
- For each DEX protocol/version, implement:
  - protocol dimension entry with scripts, policies, active ranges, and source references;
  - pool state decoder;
  - order/intent decoder where possible;
  - exact trade reconstruction or documented fallback;
  - liquidity event decoder;
  - real on-chain positive fixtures;
  - negative spoof/malformed fixtures.
- Add `dex_trade_fact` as the canonical trade fact. Preserve aggregate compatibility fields but prefer
  exact order rows when available.
- Add `dex_liquidity_event_fact` for pool init, add, remove, zap, donation, fee withdrawal, and close
  where supported by protocol semantics.
- Add LP token supply and LP holder facts where the DEX mints an LP token or equivalent position
  asset.
- Add global confirmed trade endpoint and large-trade filters.
- Add "coverage health" endpoint with protocol, versions, last decoded slot, last trade, last pool
  state, row counts, and known unsupported cases.

Quality gates:

- Each new DEX has primary source links, lode research, golden vectors, and route evidence.
- `/v1/dex/coverage` does not name a protocol until public rows are loaded and verified.
- Public pair labels do not fall back to raw fragments unless no metadata source exists and the
  fallback is intentionally formatted.
- Trade rows expose source tx/output refs and decoder metadata.
- Liquidity event totals reconcile with pool-state reserve changes for sampled pools.
- Global trade feed can be filtered by asset, pair, DEX, size, time, and finality.
- No UI or API route offers trade execution, route execution, signing, or submission.

## Milestone 3 - Price, candle, market snapshot, and returns engine

**Objective:** Turn raw DEX facts into durable market data: price, OHLCV, market snapshots, returns,
and screeners.

Implementation steps:

- Define the canonical price methodology:
  - ADA-denominated source of truth from on-chain DEX pools;
  - pool selection and weighting policy;
  - staleness rules;
  - low-liquidity filters;
  - outlier rejection;
  - confidence labels.
- Decide the USD boundary explicitly. If USD prices are introduced, add an external ADA/USD oracle
  source policy, source status, update cadence, and failure behavior. Until then, expose ADA-native
  values as first-class.
- Add durable `dex_candle_fact` for intervals used by product charts.
- Add `asset_price_tick` and `asset_market_snapshot` for current price, 24h/7d/30d volume, liquidity,
  pooled ADA, market cap, FDV, returns, and screeners.
- Add weekly, monthly, and quarterly returns tables matching TapTools returns use cases.
- Add new-pairs detection, gainers/losers, trending assets, high-volume assets, and liquidity-filtered
  rank views.
- Define circulating supply curation:
  - raw minted supply from chain;
  - optional curated circulating supply source;
  - source provenance and update workflow;
  - confidence and stale-state handling.
- Add threshold policies inspired by TapTools FAQ, but make them Kalxas-specific and explicit:
  lifetime volume, minimum liquidity/TVL, NFT collection minimum volume, and anti-wash filters.

Quality gates:

- Candle generation is deterministic and rerunnable from canonical trade facts.
- Price ticks and candles include source, liquidity, staleness, and confidence.
- Low-liquidity assets cannot dominate gainers/trending without meeting threshold policy.
- Market cap views state whether they use raw supply, curated circulating supply, or unknown supply.
- ADA-native and USD-converted values are never mixed silently.
- Query latency budgets are defined for token page, screener, and chart endpoints.
- Public docs explain methodology without implying investment advice.

## Milestone 4 - Token terminal, screener, holders, transfers, and API/UI

**Objective:** Ship a product-grade token experience comparable to TapTools token charts, market cap
lists, holders, distribution, returns, volume profiler, transfers, and liquidity pages.

Implementation steps:

- Add token search by ticker, name, fingerprint, policy, asset name, pair label, and CIP metadata.
- Add token page API:
  - overview;
  - price/candles;
  - trades;
  - pools/liquidity;
  - holders;
  - holder distribution;
  - returns;
  - transfers;
  - top traders;
  - provenance/coverage status.
- Add holder facts:
  - top balances;
  - holder buckets;
  - concentration metrics;
  - unique-holder history;
  - holder seniority.
- Add non-DEX token transfer facts and routes for large transfers, top senders, top receivers, and
  time-window trends.
- Add volume profiler views:
  - buy/sell/net volume;
  - volume by wallet value band;
  - weekly volume by DEX;
  - large-trade list;
  - top traders by total/buy/sell/net volume.
- Add token liquidity views:
  - all pools;
  - DEX distribution;
  - liquidity history;
  - LP holders;
  - liquidity netflow;
  - individual LP transactions.
- Add minimal source drilldowns on token pages:
  - price to selected pool/trade/candle inputs;
  - volume to trade facts;
  - liquidity to pool-state/liquidity-event facts;
  - holders to holder snapshot metadata;
  - transfers to transfer facts.
- Add token coverage status:
  - DEX protocols included;
  - stale/partial warnings;
  - metadata source;
  - price confidence;
  - last finalized slot.
- Build the UI as the usable market terminal first, not a marketing page:
  search, token overview, chart, trade table, pools/liquidity, holders, transfers, and source status.
- Preserve the existing observatory panels while adding product-focused market views.

Quality gates:

- Token page loads from public routes for at least the top 50 mainnet CNT assets by agreed ranking.
- Search returns stable canonical asset IDs and never relies solely on ticker uniqueness.
- Holder/transfer facts reconcile with current UTxO for sampled assets.
- Every chart/table has empty, stale, partial-coverage, and error states.
- UI labels distinguish raw chain supply, curated circulating supply, estimated price, and unknown
  metadata.
- At least one top token page exposes source drilldowns for price, volume, liquidity, holder, and
  transfer rows before the smallest credible public release is called complete.
- Coverage health is visible in API responses and in the UI for partial/stale token data.
- API contract tests cover parameter validation, pagination, sorting, and stable response shapes.
- Accessibility and responsive checks pass for the token terminal.

## Milestone 5 - Watch-only wallet intelligence, portfolio, and PnL

**Objective:** Provide TapTools-style wallet profiler and portfolio analytics without becoming a
wallet or handling secrets. The initial M5 slice is DEX/token/ADA/LP only; NFT and lending wallet
sections integrate after M7 and M8 land their source facts.

Implementation steps:

- Define wallet entity model:
  - address entity;
  - payment credential;
  - stake credential;
  - optional inferred cluster;
  - user-supplied label;
  - confidence and reason for every association.
- Add a strict watch-only user data model if accounts are introduced:
  - saved public addresses;
  - saved stake credentials;
  - labels;
  - favorites/watchlists;
  - alert preferences;
  - no keys, no signing, no transaction building.
- Build `wallet_balance_snapshot` for ADA, CNTs, and LP positions first. Add NFT balances after M7
  collection/asset facts land, and lending positions after M8 loan snapshots land.
- Build wallet trade attribution first from `dex_trade_fact` and `dex_liquidity_event_fact`. Integrate
  `nft_sale_fact` after M7 and `loan_event_fact` after M8.
- Define PnL methodology:
  - FIFO, weighted average, or selectable method;
  - realized vs unrealized;
  - price-at-trade source;
  - handling transfers in/out;
  - handling unknown cost basis;
  - handling LP positions and impermanent-loss estimates;
  - taxes explicitly out of scope unless separately scoped.
- Build wallet profiler routes:
  - overview;
  - current holdings;
  - portfolio history;
  - trade history;
  - transfer history;
  - LP activity;
  - NFT activity after M7;
  - PnL summary;
  - activity heatmap;
  - associated wallets with confidence.
- Build wallet watchlist routes and UI:
  - saved wallets;
  - large trade alerts;
  - transfer alerts;
  - risk-signal alerts;
  - no signing or trading actions.

Quality gates:

- Security review confirms no secret import, no wallet connector write permissions, no tx submission,
  and no dependency on `bean-wallet` vault flows.
- PnL outputs include methodology, confidence, unknown-cost-basis handling, and source data links.
- Associated-wallet views expose why wallets are associated and confidence, and can be disabled or
  filtered to high-confidence only.
- Transfers between a user's watched addresses are not double-counted as market buys/sells.
- Wallet labels/watchlists have privacy controls if user accounts exist.
- M5 completion does not claim NFT or lending portfolio parity; those sections remain hidden or
  explicitly marked unavailable until M7/M8 integration gates pass.
- Public copy avoids presenting estimated PnL as accounting or tax advice.

## Milestone 6 - Money flow, hot wallets, top traders, and risk signals

**Objective:** Add TapTools Pro-style ecosystem flow and notable-wallet intelligence, while keeping
heuristics explainable and reviewable.

Implementation steps:

- Define wallet value classes using ADA-native portfolio value at a point in time and confidence.
- Add money-flow aggregates:
  - total token/NFT market netflow;
  - token buy/sell volume netflow;
  - token inflow/outflow by wallet class;
  - NFT inflow/outflow by wallet class;
  - top token inflow/outflow;
  - top NFT collection inflow/outflow;
  - staking inflow/outflow where token staking protocols can be decoded;
  - liquidity inflow/outflow by pool/token.
- Add hot-wallet views:
  - top volume traders;
  - top ADA/native-asset value wallets;
  - large recent token transactions;
  - large recent NFT transactions;
  - top borrowers after lending facts land.
- Add profit leaderboard:
  - aggregate token PnL;
  - holders in profit/loss;
  - wallet ranking by total, realized, unrealized PnL;
  - ROI, average buy, average sell, current balance.
- Add risk signal model:
  - signal type;
  - evidence;
  - source;
  - confidence;
  - expiry;
  - reviewer state;
  - dispute/correction path.
- Start with objective risk signals such as suspicious liquidity withdrawal patterns, spoofed token
  metadata, known malicious policy reuse, abnormal wash-trading patterns, or contract mismatch. Avoid
  "fraudulent" labels until governance is in place.
- Add a token-staking adapter backlog only for protocols with source-researched contracts. Treat
  staking inflow/outflow as unavailable until those adapters produce facts; do not infer staking from
  ordinary token transfers.

Quality gates:

- Money-flow aggregates reconcile with underlying wallet/trade/transfer facts.
- Token-staking charts are either source-backed by `token_staking_event_fact` or explicitly absent.
- Wallet class assignment is point-in-time and reproducible.
- Top-wallet rankings have wash-trade/self-transfer filters.
- Risk labels are explainable, evidence-linked, confidence-scored, and reversible.
- Legal/product review signs off public wording before any fraud/risk label is shown.
- The UI never encourages users to copy-trade or auto-execute based on hot-wallet data.

## Milestone 7 - NFT market intelligence

**Objective:** Cover TapTools-style NFT charts, collection overviews, listings, traits, sale history,
and wallet NFT activity.

Implementation steps:

- Build collection registry:
  - policy-to-collection mapping;
  - multiple-policy collection support;
  - collection metadata;
  - royalties where available;
  - curation source and confidence.
- Expand marketplace adapters:
  - jpg.store V3 from the existing helper into production facts;
  - additional marketplaces by current Cardano volume after fresh primary-source research;
  - AMM NFT marketplace semantics where buyer/seller may not both be explicit.
- Add listing/sale/cancel facts:
  - active listing;
  - cancel;
  - sale;
  - offer/bid;
  - accept;
  - price;
  - fees/royalties where decodable;
  - buyer/seller attribution and confidence.
- Add collection metrics:
  - floor price;
  - floor depth;
  - listing count;
  - sales volume;
  - transaction count;
  - buyer activity;
  - holder distribution;
  - diamond-hand supply or equivalent never-sold metric;
  - top traders by collection.
- Add trait/rarity support:
  - trait extraction from CIP-25/CIP-68 and curated overrides;
  - trait floor;
  - average sale price;
  - trait volume;
  - listed count;
  - rarity scores with methodology.
- Add NFT wallet views:
  - current NFT holdings;
  - sale history;
  - mint history;
  - estimated mint price;
  - realized/unrealized NFT PnL where cost basis is known.

Quality gates:

- Sale-vs-cancel classification has golden fixtures and negative fixtures per marketplace.
- Floor price excludes stale/canceled/spoofed listings.
- Collection membership is curated or confidently derived; ambiguous assets are not forced into a
  collection.
- Trait parsing handles malformed metadata and does not crash pages.
- NFT pages disclose marketplace coverage and whether buyer/seller attribution is exact or inferred.
- Wallet NFT PnL labels unknown mint/cost basis clearly.

## Milestone 8 - Lending and borrowing analytics

**Objective:** Add TapTools-style lending market overview, borrowing pages, loan health, top
borrowers, and watch-only loan history.

Implementation steps:

- Perform fresh primary-source protocol inventory for active Cardano lending protocols before
  choosing adapters. Do not rely on stale protocol lists.
- Define lending adapter contract:
  - protocol/version;
  - scripts;
  - market assets;
  - datum/redeemer layouts;
  - oracle dependencies;
  - loan lifecycle events;
  - position snapshot rules.
- Implement `loan_event_fact`:
  - open/borrow;
  - repay;
  - collateral add/remove;
  - interest accrual event if protocol-visible;
  - liquidation;
  - close/refinance.
- Implement `loan_position_snapshot`:
  - borrower/lender where visible;
  - debt asset/amount;
  - collateral asset/amount;
  - health factor;
  - repayment/due date where protocol-defined;
  - interest due;
  - oracle price source and timestamp.
- Add lending market pages:
  - market overview;
  - borrowing by token;
  - loan health table;
  - top borrowers;
  - protocol coverage;
  - liquidation/recent event feed.
- Integrate debt/loan sections into watch-only wallet portfolio views.

Quality gates:

- Every lending health factor states protocol formula and oracle source.
- Oracle failures/staleness produce partial/stale states, not silent wrong values.
- Protocol adapters have real on-chain fixtures for each lifecycle event.
- No route offers liquidation execution, auto-repay, refinance execution, or transaction signing.
- Lending data includes warnings that health factors are estimates unless exact protocol state and
  oracle data are decoded at the same point.

## Milestone 9 - Real-time streams, mempool overlays, and alerts

**Objective:** Make Kalxas real-time where it can be real-time, without mixing pending signals into
settled metrics.

Implementation steps:

- Finish deterministic mainnet mempool body capture evidence.
- Prove live pending DEX order detection end to end:
  - captured body;
  - decoded intent;
  - stream event;
  - consumed-output reconciliation;
  - final confirmed trade link.
- Extend stream events:
  - confirmed global trade;
  - pending order;
  - large transfer;
  - large NFT sale/listing;
  - liquidity add/remove;
  - risk signal;
  - watched wallet activity.
- Add replay/resume semantics for stream clients.
- Add route-level freshness metadata and stream health endpoint.
- Add alert infrastructure for watchlists:
  - server-side saved watchlists if user accounts exist;
  - client-only local watchlists if not;
  - email/webhook/browser notifications only after product/security review.

Quality gates:

- Confirmed and pending stream event types are separate.
- Pending events expire or reconcile to confirmed/canceled/unknown states.
- Stream clients can reconnect without duplicate user-visible events.
- Mempool capture remains non-contaminating and cannot re-emit captured txs.
- Alerts do not contain private data beyond user-supplied public addresses/assets.
- No alert contains an execution action.

## Milestone 10 - Open API product

**Objective:** Turn the current public routes into a durable, documented, versioned data API.

Implementation steps:

- Define route families:
  - `/v1/assets/*`;
  - `/v1/markets/*`;
  - `/v1/dex/*`;
  - `/v1/wallets/*`;
  - `/v1/nfts/*`;
  - `/v1/lending/*`;
  - `/v1/streams/*`;
  - `/v1/coverage/*`;
  - `/v1/status/*`.
- Write OpenAPI specs for all public routes.
- Add examples for common TapTools-like workflows:
  token page, chart candles, trades, holders, liquidity, wallet overview, NFT collection, lending
  loan health, global trades, and stream subscription.
- Add response metadata:
  - data source;
  - freshness;
  - coverage;
  - finality;
  - confidence;
  - pagination cursor;
  - deprecation hints.
- Add versioning policy and deprecation window.
- Add rate limiting and API keys if the product needs controlled access. Keep public/no-key routes
  for core observability if desired, but make limits explicit.
- Add route contract tests and generated client smoke tests.
- Add API status page or status endpoint, including Worker/deploy version, schema version, latest
  successful backfill run IDs, and per-network freshness.

Quality gates:

- OpenAPI validates in CI.
- Every documented example runs against staging or production.
- Authenticated and unauthenticated route behavior is tested if keys are introduced.
- Rate-limit errors have stable shapes.
- Route latency and ClickHouse query budgets are measured.
- Public route evidence includes Worker/deploy version after the status endpoint lands.
- Public docs do not advertise unsupported protocols/features.

## Milestone 11 - TapTools-plus differentiators

**Objective:** Add features that make Kalxas more rigorous than a typical market dashboard.

Implementation steps:

- Add "why this number" drilldowns from UI rows to source facts, transaction refs, protocol decoder,
  and confidence reason.
- Add public decoder coverage health:
  - DEX;
  - NFT marketplace;
  - lending protocol;
  - known unsupported versions;
  - last successful backfill;
  - last public route sample.
- Add reproducible evidence bundles for every production market-data reload.
- Add point-in-time query support for token, wallet, NFT, and lending snapshots where data permits.
- Add anomaly and data-quality monitors:
  - reserve discontinuities;
  - candle gaps;
  - impossible prices;
  - duplicate trades;
  - holder-count jumps;
  - stale metadata;
  - route count regressions.
- Add public methodology pages for price, volume, liquidity, PnL, holder distribution, risk signals,
  NFT floor, and lending health.
- Add downloadable research exports where practical, with rate limits and schema versions.

Quality gates:

- At least one top token page supports source drilldown from price, volume, liquidity, holders, and
  trade rows.
- Coverage status fails closed when a decoder/backfill is stale or incomplete.
- Data-quality alerts are connected to operational runbooks.
- Public methodology pages match code paths and tests.
- Evidence bundles are enough for another engineer to reproduce row counts and sample facts.

## Milestone 12 - Launch hardening, operations, and governance

**Objective:** Make the TapTools-plus surface maintainable as a production data product.

Implementation steps:

- Add runbooks for:
  - DEX decoder release;
  - NFT marketplace decoder release;
  - lending decoder release;
  - backfill/reload;
  - ClickHouse migration;
  - Worker deploy;
  - route evidence capture;
  - data-quality incident;
  - metadata curation;
  - risk-signal review.
- Add dashboards and alerts for:
  - route latency;
  - route errors;
  - ClickHouse query failures;
  - stale data;
  - row-count regressions;
  - stream health;
  - backfill duration;
  - decoder rejects.
- Add curation workflows:
  - token metadata overrides;
  - circulating supply submissions;
  - NFT collection mapping;
  - risk-label disputes;
  - protocol integration requests.
- Add data-retention and privacy policy for user watchlists if accounts exist.
- Add product support docs and "known coverage limitations" pages.
- Decide commercial/API packaging only after data quality and route reliability are proven.

Quality gates:

- Every production feature has an owner, runbook, route evidence script, and data-quality monitor.
- Metadata/risk curation has audit trail and rollback.
- User-stored watchlists, labels, and alerts have privacy/security review.
- Support docs state exactly what Kalxas does not do: no custody, no wallet, no trading execution.
- Launch checklist includes legal/product/security signoff for wallet/risk/lending surfaces.

## Recommended execution sequence

The full roadmap is large. The practical order is:

1. Complete M0 and M1 first. Without provenance and data contracts, later pages will encode weak
   assumptions into product UI.
2. Complete M2 and M3 next. Token pages, wallet PnL, NFT pricing, and lending health all depend on
   reliable prices, trades, liquidity, and candles.
3. Ship a narrow M4 token terminal for top assets before building broad wallet features.
4. Add M5/M6 wallet intelligence only after prices/trades are stable enough for PnL.
5. Add M7 NFT and M8 lending as adapter programs with the same discipline as DEX.
6. Expand M9 streams and M10 API product once the underlying facts are stable.
7. M11/M12 are cross-cutting and should start early, but should not substitute for decoder/data
   correctness.

The smallest credible public "TapTools-plus" release is M0-M4 plus parts of M9/M10:

- DEX coverage beyond the current Minswap V1/V2 plus SundaeSwap V3 public set, starting with
  WingRiders public-row rollout.
- Canonical trades, liquidity events, prices, candles, and token market snapshots.
- Token search and token pages with charts, pools, trades, holders, transfers, returns, and coverage
  status.
- Global confirmed trade feed and clearly separated pending overlay.
- OpenAPI docs for the token/DEX surface.
- Public source drilldowns and decoder coverage health from the minimal M1/M4 implementation.

Wallet, NFT, lending, and risk surfaces should not be marketed as complete until their own adapter
and confidence gates pass.

## Critical review

This roadmap is intentionally comprehensive, but there are real risks.

**Scope risk:** TapTools covered many product categories. Building all of them at once would dilute
decoder quality and create misleading UI. The mitigation is to gate the public release around M0-M4
and treat wallet/NFT/lending/risk as later adapter programs.

**DEX-maintenance risk:** Cardano protocols have bespoke scripts and datum layouts. ADR-0028 already
identifies per-DEX decoder maintenance as the recurring cost. The mitigation is small versioned
decoders, primary-source contract research, real fixtures, negative fixtures, and public coverage
health.

**P&L ambiguity:** Wallet PnL is method-dependent and polluted by transfers, airdrops, unknown
cost basis, LP positions, NFT mints, and lending collateral. The mitigation is explicit methodology,
unknown-cost labels, confidence bands, and no tax/accounting claims.

**Wallet-clustering risk:** Associated-wallet features can create false associations and privacy
problems. The mitigation is confidence-scored edges, reason codes, conservative defaults, and no
claim that inferred clusters are identity.

**Risk/fraud-label risk:** A black-box fraud score can be harmful and hard to defend. The mitigation
is to start with objective risk signals, evidence drilldowns, expiry, review state, and dispute paths.
Avoid public "fraudulent" labels until governance exists.

**NFT adapter risk:** NFT marketplaces include listing, offer, AMM, cancel, royalty, and trait
semantics that vary by marketplace and version. The mitigation is marketplace-specific adapters and
clear coverage disclosures; do not infer buyer/seller where the marketplace model cannot prove it.

**Lending risk:** Loan health depends on protocol formula, collateral/debt state, and oracle prices at
the same point in time. Wrong health factors are high impact. The mitigation is protocol-specific
formula tests, oracle-source disclosure, stale-state handling, and no liquidation execution.

**USD-price risk:** ADA-native on-chain pricing is in scope; USD pricing requires an external feed.
The mitigation is to keep ADA values first-class and mark USD values as externally sourced, stale, or
unavailable.

**Commercial API risk:** TapTools had subscription tiers, but copying commercial packaging before data
quality is proven would optimize the wrong layer. The mitigation is to implement OpenAPI, route
contracts, quotas, and status first; decide pricing later.

**Product-boundary risk:** Portfolio/watchlist UX can drift into wallet UX, and price/route UX can
drift into trading UX. The mitigation is an explicit boundary gate in every milestone and a code
review checklist that rejects secret handling, signing, transaction building, and submission paths in
Kalxas market intelligence.

**Stale-source risk:** TapTools GitBook pages have different update dates and the feature catalog may
lag the historical product. The mitigation is to cite the official docs as the capability source used
for this plan and re-run the capability inventory before each major launch.

## Immediate next actions

1. Land this research and roadmap in lode.
2. Open an ADR for canonical market facts, provenance, decoder versioning, and finality states.
3. Reconcile docs to the current public set
   `MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3,WINGRIDERS_V2`; keep WingRiders stableswap/unproven variants
   and future reload evidence open in the current `bean-cnt-dex-analytics` plan.
4. Design and migrate `dex_trade_fact`, `dex_liquidity_event_fact`, and durable candle/price tables.
5. Build the first token terminal slice around top mainnet CNT assets using public routes and source
   drilldowns.
6. Defer wallet PnL, NFT traits, lending health, and risk labels until the DEX/price foundation is
   stable and publicly evidenced.
