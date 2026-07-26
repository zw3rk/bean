---
type: Research
title: "TapTools-plus vs Kalxas capability comparison"
---

# TapTools-plus vs Kalxas capability comparison

**Date:** 2026-06-27

**Purpose:** Capture the point-in-time comparison between the shared TapTools market-analysis
chat, the official TapTools feature catalog, and the current Kalxas/cardano-bean codebase. This
research grounds the implementation plan in
[kalxas-taptools-plus-roadmap.md](../../plan/kalxas-taptools-plus-roadmap.md).

**Method:** The review used the shared ChatGPT conversation
(<https://chatgpt.com/share/6a3f6b15-a198-83e8-997e-5c20d1efce0a>), official TapTools GitBook
pages, three read-only repo subagent passes, and live route checks against
`https://sentry-api.kalxas.com` on 2026-06-27. The dated public-route evidence is archived in
[2026-06-27-kalxas-market-api-baseline.md](../../reports/2026-06-27-kalxas-market-api-baseline.md).

## Product boundary

Kalxas should become a read-only, non-custodial Cardano market-intelligence system. It should not
become a DEX, a trade executor, a transaction router, a private-key custodian, or a proper wallet.
Read-only portfolio and wallet intelligence are in scope only when they are derived from public
chain data or user-supplied addresses. Any feature that requires seed phrases, private keys,
transaction signing, transaction submission on a user's behalf, delegated trading, or custody is out
of scope for Kalxas.

That boundary changes how TapTools parity is interpreted:

- TapTools swap integrations are evidence that users expect execution-adjacent context, but Kalxas
  should stop at prices, pools, routes as data, warnings, and links to external tools.
- TapTools portfolio and wallet profiler features are evidence for watch-only analytics, not for
  building a wallet.
- TapTools fraud/risk features are evidence for explainable risk signals, not absolute accusations
  or black-box labels.

## Bottom line

The shared chat's thesis is directionally right, but behind the current repo/Kalxas state as of
2026-06-27. Kalxas already has more than the "ledger substrate": it has a partial
market-intelligence layer with Cardano native token rows, holder counts, CIP-26 label enrichment,
DEX pool state, swaps, volume, OHLC queries, public DEX/CNT routes, and an observatory UI.

It is not TapTools-equivalent yet. The largest missing value remains the same class of work the
shared chat identified: broad protocol decoders, canonical semantic facts, durable price/candle
models, liquidity events, wallet/PnL, NFT market facts, lending facts, curation, confidence and
decoder versioning, and product-grade API/UI surfaces.

The near-term leverage is to make the existing `dex_swap`, `dex_pool_state`, and OHLC foundation
production-grade across more DEXs, add canonical liquidity events and provenance, then build a real
token terminal/API before expanding to read-only wallet intelligence, NFTs, and lending.

## TapTools source basis

Official TapTools docs describe TapTools as an advanced Cardano token, NFT, and wallet tracking
platform and list its feature areas in the GitBook index
(<https://taptools.gitbook.io/taptools>, <https://taptools.gitbook.io/taptools/llms.txt>).

The feature sources used here:

- Token charts: price, percent change, real-time chart, volume, pooled ADA, holders, market cap,
  last 500 trades, wallet profiler preview, and buy/sell chart markers
  (<https://taptools.gitbook.io/taptools/free-features/charts/tokens>).
- NFT charts: floor chart, volume, holders, market cap, ATH sale, real-time listings and trades,
  buyer/seller display, traits, rarity, and sale history
  (<https://taptools.gitbook.io/taptools/free-features/charts/nfts>).
- Portfolio: multiple wallets, trended total value, staking rewards, token/NFT/LP holdings, debt,
  loans, trade history, portfolio breakdown, and asset performance
  (<https://taptools.gitbook.io/taptools/free-features/portfolio>).
- Market overview: dashboards for tokens, NFTs, and lending protocols
  (<https://taptools.gitbook.io/taptools/free-features/market-overview>).
- Global trades: all token trades on Cardano DEXs in real time with large-trade filters
  (<https://taptools.gitbook.io/taptools/free-features/global-trades>).
- Holders and returns: top holders, supply distribution, weekly/monthly/quarterly returns
  (<https://taptools.gitbook.io/taptools/holders>,
  <https://taptools.gitbook.io/taptools/returns>).
- Borrowing: loan health, debt, collateral, loan count, health factor, and top borrowers
  (<https://taptools.gitbook.io/taptools/borrowing>).
- Wallet profiler: overview, portfolio, associated wallets, trade history, mint history, loan
  history, and ownership history
  (<https://taptools.gitbook.io/taptools/pro-features/wallet-profiler>,
  <https://taptools.gitbook.io/taptools/pro-features/wallet-profiler/overview>,
  <https://taptools.gitbook.io/taptools/pro-features/wallet-profiler/portfolio>,
  <https://taptools.gitbook.io/taptools/pro-features/wallet-profiler/associated-wallets>,
  <https://taptools.gitbook.io/taptools/pro-features/wallet-profiler/trade-history>).
- Money flow and hot wallets: ecosystem netflow, token/NFT inflow/outflow by wallet size, staking
  flows, liquidity flows, top volume traders, total ADA, token transactions, and NFT transactions
  (<https://taptools.gitbook.io/taptools/pro-features/money-flow>,
  <https://taptools.gitbook.io/taptools/pro-features/hot-wallets>).
- Token Pro pages: volume profiler, distribution, profit leaderboard, transfers, staking, and
  liquidity (<https://taptools.gitbook.io/taptools/pro-features/tokens/volume-profiler>,
  <https://taptools.gitbook.io/taptools/pro-features/tokens/distribution>,
  <https://taptools.gitbook.io/taptools/pro-features/tokens/profit-leaderboard>,
  <https://taptools.gitbook.io/taptools/pro-features/tokens/transfers>,
  <https://taptools.gitbook.io/taptools/pro-features/tokens/liquidity>).
- NFT Pro pages: overview, listings, and traits
  (<https://taptools.gitbook.io/taptools/pro-features/nfts/overview>,
  <https://taptools.gitbook.io/taptools/pro-features/nfts/listings>,
  <https://taptools.gitbook.io/taptools/pro-features/nfts/traits>).
- Wallet fraud detection: risk score, flagged wallets/pools, indicators, and community voting
  (<https://taptools.gitbook.io/taptools/free-features/wallet-fraud-detection>).
- Open API: production data API, token/NFT analytics positioning, request tiers, and API docs link
  (<https://taptools.gitbook.io/taptools/taptools-open-api>).
- FAQ filters: Top 50 requires submitted circulating supply and 1,000,000 ADA lifetime volume; Top
  Gainers requires 5,000 ADA LP or 10,000 ADA TVL; NFT portfolio collections require 5,000 ADA
  lifetime volume; the TapTools API had no free version and used subscription tiers
  (<https://taptools.gitbook.io/taptools/faq>).

## Kalxas source basis

The current Kalxas/cardano-bean evidence used here:

- Full-chain index foundation and from-genesis/off-heap work:
  [bean-index-from-genesis.md](../../plan/bean-index-from-genesis.md),
  [0030-analytics-index-lsm.md](../../decisions/0030-analytics-index-lsm.md),
  [QueryIndex.java](../../../bean-index/src/main/java/com/zw3rk/bean/index/QueryIndex.java),
  [InMemoryIndex.java](../../../bean-index/src/main/java/com/zw3rk/bean/index/InMemoryIndex.java),
  and [LayeredLsmIndex.java](../../../bean-index/src/main/java/com/zw3rk/bean/index/LayeredLsmIndex.java).
- Tiered indexer and TapTools-tier adapter design:
  [0011-bean-index-component.md](../../decisions/0011-bean-index-component.md) and
  [bean-index.md](../indexer/bean-index.md).
- DEX/CNT architecture:
  [0028-dex-cnt-analytics-architecture.md](../../decisions/0028-dex-cnt-analytics-architecture.md)
  and [bean-cnt-dex-analytics.md](../../plan/bean-cnt-dex-analytics.md).
- ClickHouse DEX/CNT tables:
  [schema.sql](../../../config/sentry-clickhouse/schema.sql).
- Public DEX/CNT Worker routes and SQL:
  [worker.ts](../../../cloud/sentry-api-cf/src/worker.ts) and
  [panels.ts](../../../cloud/sentry-api-cf/src/panels.ts).
- Observatory UI:
  [index.html](../../../cloud/sentry-api-cf/public/index.html) and
  [panel-format.js](../../../cloud/sentry-api-cf/public/panel-format.js).
- CNT analytics and metadata:
  [AssetAnalytics.java](../../../bean-index/src/main/java/com/zw3rk/bean/index/AssetAnalytics.java),
  [CntAssetRows.java](../../../bean-index/src/main/java/com/zw3rk/bean/index/cnt/CntAssetRows.java),
  [Cip25.java](../../../bean-index/src/main/java/com/zw3rk/bean/index/cnt/Cip25.java),
  [Cip68.java](../../../bean-index/src/main/java/com/zw3rk/bean/index/cnt/Cip68.java),
  and [Cip26Registry.java](../../../bean-index/src/main/java/com/zw3rk/bean/index/cnt/Cip26Registry.java).
- DEX registry and trade tracking:
  [Dex.java](../../../dex-pending/src/main/java/com/zw3rk/bean/dex/pending/Dex.java),
  [DexRegistry.java](../../../bean-index/src/main/java/com/zw3rk/bean/index/dex/DexRegistry.java),
  [DexTradeTracker.java](../../../bean-index/src/main/java/com/zw3rk/bean/index/dex/DexTradeTracker.java),
  and [DexCntEnricher.java](../../../bean-index/src/main/java/com/zw3rk/bean/index/dex/DexCntEnricher.java).
- SundaeSwap V3 public/backfill state:
  [sundaeswap.md](sundaeswap.md) and
  [sundae-v3-backfill.md](../../runbooks/sundae-v3-backfill.md).
- NFT floor prototype:
  [NftMarketplace.java](../../../bean-index/src/main/java/com/zw3rk/bean/index/defi/NftMarketplace.java).
- Pending DEX order and mempool plumbing:
  [PendingOrderDetector.java](../../../dex-pending/src/main/java/com/zw3rk/bean/dex/pending/PendingOrderDetector.java),
  [PendingOrders.java](../../../dex-pending/src/main/java/com/zw3rk/bean/dex/pending/PendingOrders.java),
  [PendingDexOrderPushSink.java](../../../sentry-ingest/src/main/java/com/zw3rk/bean/sentry/ingest/PendingDexOrderPushSink.java),
  [LocalTxMonitorClient.java](../../../network-protocols/src/main/java/com/zw3rk/bean/network/protocols/localtxmonitor/LocalTxMonitorClient.java),
  and [CapturingTxConsumer.java](../../../sentry-protocol/src/main/java/com/zw3rk/bean/sentry/protocol/CapturingTxConsumer.java).
- Streaming API:
  [chain-hub-do.ts](../../../cloud/sentry-api-cf/src/chain-hub-do.ts) and
  [observatory-streaming-deploy.md](../../runbooks/observatory-streaming-deploy.md).
- Wallet boundary:
  [WalletVault.java](../../../bean-wallet/src/main/java/com/zw3rk/bean/wallet/vault/WalletVault.java)
  stores secrets for `bean-wallet`; Kalxas analytics should stay outside that module and avoid secret
  handling.

## Live public Kalxas evidence

Checked against `https://sentry-api.kalxas.com` on 2026-06-27; see the reproducible command/output
bundle in
[2026-06-27-kalxas-market-api-baseline.md](../../reports/2026-06-27-kalxas-market-api-baseline.md):

| Route | Result |
|---|---|
| `/v1/dex/coverage?network=mainnet` | `implemented_dexes` reported `MINSWAP_V1` and `MINSWAP_V2`; `next_decoders` reported `SUNDAESWAP_V3`, `WINGRIDERS`, `MUESLISWAP`, `GENIUSYIELD`, `SPLASH_SPECTRUM`, and `VYFINANCE`. |
| `/v1/dex/pools?network=mainnet` | Returned 200 rows. |
| `/v1/dex/volume?network=mainnet` | Returned 100 rows. The top row was SNEK/ADA with 407,290 trades. |
| `/v1/cnt/tokens?network=mainnet` | Returned 100 rows. The top row was HOSKY with CIP-26 ticker/name enrichment. |
| `/v1/dex/trades?network=mainnet&pair=<top-pair>&limit=3` | Returned 3 rows for the current top pair. The pair was derived from `/v1/dex/volume`; `/v1/dex/trades` is not a blank global route today. |
| `/v1/dex/ohlc?network=mainnet&pair=<top-pair>&interval=3600` | Returned 27,045 rows for the current top pair. |
| `/v1/mempool?network=mainnet` | Returned zero rows during this check. |

This 2026-06-27 evidence distinguishes production/public capability from local code, but it predates
the later SundaeSwap V3 and WingRiders V2 production backfill/load/deploy evidence. Current alpha
public rows include `MINSWAP_V1`, `MINSWAP_V2`, `SUNDAESWAP_V3`, and WingRiders V2
constant-product rows; WingRiders stableswap and unproven variants are not claimed.

## Capability matrix

| Area | TapTools capability | Kalxas today | Gap / decision |
|---|---|---|---|
| Chain/index substrate | Implied by all analytics. | Strong from-genesis/live index, rollback-aware query layers, off-heap/LSM work, full UTxO/datum/native-asset substrate. | Not the bottleneck. Future work should preserve point-in-time and rollback semantics. |
| CNT metadata and holders | Token identity, market cap lists, holders, distribution, filters. | Supply, holder count, first mint slot, CIP-25/CIP-68/CIP-26 enrichment, `/v1/cnt/tokens`, `/v1/cnt/token`. | Needs token search, top holders, holder distribution history, seniority, circulating-supply curation, and explicit inclusion thresholds. |
| Token charts | Price, percent change, real-time chart, volume, pooled ADA, holders, market cap, last 500 trades. | DEX pool state, swaps, volume, OHLC route, observatory DEX panels. | Needs durable price engine, canonical candles, token page, all-DEX trade feed, price confidence, market-cap/FDV/circulating-supply policy. |
| DEX coverage | Aggregated Cardano DEX trade/liquidity coverage. | Public alpha coverage is Minswap V1/V2, SundaeSwap V3, and WingRiders V2 constant-product rows. | Next add MuesliSwap, GeniusYield, Splash/Spectrum, VyFinance, Danogo/Dano Finance, and any active high-volume successors after fresh primary-source or accepted inferred-source research plus real-vector/load evidence. |
| Liquidity | Unified liquidity across integrated DEXs, liquidity distribution, LP holders, farmers, liquidity netflow, LP transactions. | `dex_pool_state` and reserve/TVL-like data exist; no canonical liquidity-event table. | Add `dex_liquidity_event`, LP token holder facts, add/remove/zap classification, pool-level and token-level liquidity histories. |
| Global trades | Real-time all-token DEX trade feed with large-trade filters. | `/v1/dex/trades` exists for pair-scoped confirmed rows; streaming hub exists; pending order path is partial. | Add all-DEX/global trade endpoint and stream, large-trade filters, confirmed-vs-pending separation, route tests and freshness SLOs. |
| Top traders / profit leaderboard | Wallet rankings by volume, buy/sell/net volume, realized/unrealized PnL, ROI, average buy/sell. | No product-grade wallet/PnL model. | Build watch-only wallet dimensions, trade attribution, price-at-trade, cost-basis lots, PnL methodology, and confidence bands. |
| Portfolio / wallet profiler | Multiple wallets, holdings, LP, debt, loans, trended value, associated wallets, activity patterns, trade/mint/loan/ownership history. | Address/UTxO query primitives exist, but a wallet entity model does not. `bean-wallet` exists separately and stores secrets; Kalxas public analytics does not. | Implement read-only address/watchlist analytics only. Do not import or store secrets, sign transactions, submit orders, or become a wallet. |
| Money flow / hot wallets | Market netflow, wallet-size classes, token/NFT inflow/outflow, staking/liquidity flow, notable wallets. | Not present as a market product. | Requires wallet clustering policy, transfer facts, wallet value bands, and explainable aggregation. Must guard against false associations. |
| Wallet fraud detection | Risk scores, flagged wallets/pools, community voting, explainable indicators. | Not present. | Treat as high-risk product. Start with evidence-backed risk signals, not absolute fraud labels. Add review/dispute governance before public labels. |
| NFTs | NFT floor chart, listings, trades, buyer/seller, sale history, traits, rarity, listings depth, top NFT traders. | CIP-25/CIP-68 metadata parsing; jpg.store V3 floor helper prototype. | Add NFT collection registry, listing/sale/cancel facts, marketplace adapters, floor/depth, traits/rarity, collection pages, wallet NFT history. |
| Lending/borrowing | Lending overview, loan health, collateral, interest, repayment, top borrowers, loan history. | Not implemented in production analytics. | Add lending protocol registry, loan lifecycle facts, position snapshots, valuation/oracle policy, health-factor methodology. |
| Open API | Production token/NFT analytics API with subscription tiers and docs. | Public read-only Worker routes exist, but no full OpenAPI/key/tier/usage product. | Add OpenAPI, route versioning, auth/rate limits if needed, SDK/examples, status/freshness metadata, contract tests. |
| Swaps/trading | TapTools integrated DexHunter swap UX. | Kalxas has no user trading execution. | Explicitly out of scope. Kalxas may provide read-only pool/price/route context but must not construct, sign, submit, or custody user trades. |
| News/social/onboarding/tax | TapTools docs list news, X feed, onboarding, TapTax. | Not part of current Kalxas analytics. | Lower priority and not required for TapTools-style market-data parity unless product strategy expands beyond on-chain intelligence. |

## What Kalxas already has

Kalxas has enough substrate to move directly into productized market intelligence:

- `bean-index` already indexes chain-derived entities, output refs, addresses, stake credentials,
  assets, metadata, datums, scripts, handles, pool data, and DEX facts.
- CNT rows already expose supply, holder counts, first mint slot, and registry labels.
- DEX rows already exist in ClickHouse for pool state, swaps, CNT assets, and daily volume.
- Public Worker routes already expose DEX pools, pairs, volume, trades, OHLC, DEX coverage, CNT token
  lists, CNT token details, and mempool rows.
- The observatory UI already consumes those routes.
- Streaming transport exists and pending DEX order event types are wired, though deterministic mainnet
  mempool proof remains open.

The current implementation is therefore not a blank-sheet TapTools build. It is a productization and
semantic-completeness program over an already-running chain/CNT/DEX foundation.

## Main gaps

The gaps that matter most:

1. Public DEX coverage is still narrow.
2. Decoder provenance and confidence are not strong enough on every market row.
3. Liquidity events are not first-class facts.
4. Price/candle/market snapshot logic is not yet a durable product-grade mart.
5. Token pages/search/screener/API docs are not yet TapTools-grade.
6. Wallet/PnL/top-trader/watchlist features do not exist as watch-only analytics.
7. NFT marketplace facts are prototypes, not product coverage.
8. Lending/borrowing facts are missing.
9. Risk/fraud labels need governance and explainability before public exposure.
10. The API product lacks OpenAPI docs, route contracts, versioning policy, API-key/rate-limit
    strategy, and freshness/status fields.

## Implementation implication

The correct sequencing is not "build a wallet" or "add a swap button." It is:

1. Harden the canonical event/data contracts, provenance, and decoder gates.
2. Finish DEX breadth and quality: exact trades, liquidity events, pool state, candles, prices.
3. Build token terminal/API surfaces around those facts.
4. Add watch-only wallet intelligence and PnL after price/trade facts are trustworthy.
5. Add NFT and lending protocol adapters with the same decoder discipline.
6. Add plus features that TapTools did not emphasize: data-lineage drilldowns, decoder confidence,
   finalized-vs-volatile labels, reproducible evidence packages, and public coverage health.
