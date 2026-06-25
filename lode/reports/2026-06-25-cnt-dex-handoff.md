---
type: Report
title: "Hand-off — CNT/DEX analytics (2026-06-25)"
---

# Hand-off — CNT/DEX analytics (2026-06-25)

The CNT + DEX analytics engine is **built, tested, and on `master` @ `f05b99a9`**. This is what's done,
what's operator-gated, and how to take it live. Plan: `lode/plan/bean-cnt-dex-analytics.md`; decision:
[ADR-0028](../decisions/0028-dex-cnt-analytics-architecture.md); research: `lode/research/dex/`.

## Done & verified (in the codebase, tested)
**`bean-index/.../dex/`** (the engine, bean-index is authoritative):
- `DexRegistry`/`DexDef` + `MinswapV1`/`MinswapV2` — pool identification by pool-NFT policy, orders by
  script cred. `Pools.latestPerPool` (shared block→pool fold).
- Pool decode → `PoolState` (reserves from the UTxO value; fee const V1 / inline-datum-field-6 V2).
- `DexPoolTracker` (rollback-aware latest pool state) · `Swaps.fromDelta` (net swap from reserve delta) ·
  `DexTradeTracker` (per-pair ADA volume + recent trades, rollback-aware) · `Ohlc` (candles) ·
  `Arbitrage` (cross-pool spread) · `DexCntEnricher` (block→ClickHouse JSONEachRow) ·
  `PendingOrderDetector`/`PendingOrders` (mempool overlay logic).
- Tokens: `Cip26Cache` (fail-closed), `AssetAnalytics.leaderboard`, `QueryIndex.mintedAssets()`,
  `EntityApi.asset()/tokens()`. Serving: `http/DexApi` (`/dex/pools,pool,pairs,volume,trades,ohlc`).
- ClickHouse schema (`config/sentry-clickhouse/schema.sql`): `dex_pool_state`, `dex_swap`, `cnt_asset`,
  `dex_volume_daily` MV. cf-worker (`cloud/sentry-api-cf`): `/v1/dex/*` + `/v1/cnt/*` (+ 7 builder tests).
  Observatory: DEX-pools + top-tokens panels (`public/index.html`).

## Operator-gated — to take live (in order)
1. **ClickHouse (Box A):** apply the new tables/MV from `config/sentry-clickhouse/schema.sql`.
2. **Enricher fold (P3.T3.2):** wire a service that runs `DexCntEnricher.enrich` over captured blocks and
   INSERTs `poolStateRow`/`swapRow` into `dex_pool_state`/`dex_swap`; populate `cnt_asset` from
   `AssetAnalytics`. (`DexCntEnricher` is in bean-index — the service needs a bean-index dep or a small
   shared-decoder extraction; the fold + row rendering are tested, only the wiring + INSERT remain.)
3. **cf-worker:** `wrangler deploy` (the routes + SQL are merged on master).
4. **Observatory:** deploy `public/index.html` (panels fetch `/v1/dex/pools` + `/v1/cnt/tokens`).
5. **Differential cross-check:** run the gated diff vs Minswap API / TapTools (see
   `lode/research/dex/differential-harness.md`); append real on-chain pool captures to
   `DexGoldenVectorsTest`.

## Gated on external dependencies
- **Real-time mempool overlay (P4 live):** needs the **inbound mempool feed**, which is gated on the
  sentry inbound fix — **add the sentry anycast (`137.66.56.242` / `2a09:8280:1::12f:d029:0`) to the
  preprod relay path on `:3002`** (`x.zw3rkpool.com` is currently a single host; preview already works,
  mainnet is a trickle). See `sentry-mempool-capture-inbound` (memory). Once inbound flows, wire
  `PendingOrderDetector` over the mempool stream + push `PendingOrders.eventJson` over the SSE hub, and
  source the consumed-output set (for `reconcile`) from the index's spend tracking.
- **Per-order V2 intent decode:** the V2 order `step` Constr indices need verifying against a live datum
  (research flagged this) before decoding per-order direction/amounts; the net-delta swap path doesn't
  need it.
- **More DEXs** (SundaeSwap/WingRiders/…): add a `DexDef` after researching each one's identifiers — the
  registry is proven extensible; pattern in `lode/research/dex/minswap.md`.

## Notes
- bean-index is the **authority**; the sentry/ClickHouse cache is a derived view — reconcile it against
  bean-index. Confirmed (index) vs pending (mempool) are kept distinct.
- USD pricing is out of scope (ADA/token-denominated on-chain); optionally read Charli3/Orcfax on-chain
  price datums later.
- `make verify-rules` was not re-run end-to-end this session (per-module `:bean-index:check`-level
  verification + the cf node-test were); run it before any release tag.
