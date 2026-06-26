---
type: Report
title: "Hand-off — CNT/DEX analytics (2026-06-25)"
---

# Hand-off — CNT/DEX analytics (2026-06-25)

The CNT + DEX analytics engine is **built and tested in the `work/cnt-dex-progress` worktree**. This is
what's done, what's operator-gated, and how to take it live. Plan: `lode/plan/bean-cnt-dex-analytics.md`;
decision: [ADR-0028](../decisions/0028-dex-cnt-analytics-architecture.md); research: `lode/research/dex/`.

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
  `dex_volume_daily` MV. cf-worker (`cloud/sentry-api-cf`): `/v1/dex/{pools,pairs,trades,volume,ohlc}`
  + `/v1/cnt/{tokens,token}`.
  Observatory: DEX-pools + top-tokens panels (`public/index.html`).

## Operator-gated — to take live (in order)
1. **ClickHouse (Box A):** apply the new tables/MV from `config/sentry-clickhouse/schema.sql`.
   Schema-only command:
   `clickhouse-client --multiquery < config/sentry-clickhouse/schema.sql`.
2. **CIP-26 mirror (Box B):** provision or refresh a local Cardano Token Registry mirror before the
   export:
   `REGISTRY_MIRROR=/srv/bean-index/cip26-registry`,
   `scripts/cip26-registry-refresh.sh "$REGISTRY_MIRROR"`, then
   `CIP26_MAPPINGS_DIR=$REGISTRY_MIRROR/mappings`.
   Record `$REGISTRY_MIRROR/source.properties` next to the export output path in the production lode
   note. Without `--cip26-dir`, CNT rows keep empty `ticker`/`name` and degraded `decimals` defaults.
3. **Authoritative Box B export:** run the settled-chain exporter from `bean-index` and load its rows:
   `gradle :bean-index:cntDexExport -PcntDexExportArgs="--network=mainnet --immutabledb=/srv/bean-index/fg/mainnet-fg.db --off-heap-index=/srv/bean-index/fg/mainnet-lsm-idx --cip26-dir=/srv/bean-index/cip26-registry/mappings --out-dir=sentry-cnt-dex"`,
   then `config/sentry-clickhouse/load.sh sentry-ingest-data sentry-enriched sentry-forks sentry-validated sentry-cnt-dex`.
   The exporter replays all eras, emits `dex_pool_state`, `dex_swap`, and a final `cnt_asset` snapshot
   from `AssetAnalytics`; on mainnet, use `--off-heap-index` so the final CNT snapshot comes from the
   existing Box B LSM instead of rebuilding the whole UTxO/asset state in heap, and use `--cip26-dir`
   so the CNT snapshot is registry-enriched. Its file mode overwrites JSONL atomically; avoid
   re-loading the same
   `dex_swap.jsonl` into an already-populated table because `dex_swap` is append-only. For a full
   same-network reload, clear the derived tables first:
   `clickhouse-client --multiquery --query "TRUNCATE TABLE sentry.dex_swap; TRUNCATE TABLE sentry.dex_pool_state; TRUNCATE TABLE sentry.cnt_asset"`.
   After load, run
   `NETWORK=mainnet REQUIRE_CIP26_METADATA=1 config/sentry-clickhouse/cnt-dex-verify.sh -- <clickhouse args>`
   on Box A to check counts, freshness, duplicate swaps, daily volume rows, and non-empty registry
   metadata coverage.
4. **cf-worker:** set secrets if missing, then deploy `cloud/sentry-api-cf` from this worktree once the
   branch lands:
   `cd cloud/sentry-api-cf && wrangler secret put CLICKHOUSE_PASSWORD`,
   `cd cloud/sentry-api-cf && wrangler secret put STREAM_INGEST_TOKEN`,
   and `make sentry-api-cf-deploy`.
5. **Observatory:** deploy `public/index.html` (panels fetch `/v1/dex/pools` + `/v1/cnt/tokens`).
6. **Differential cross-check:** run the gated diff vs Minswap API / TapTools (see
   `scripts/dex-pool-differential.sh` and `lode/research/dex/differential-harness.md`); append real on-chain pool captures to
   `DexGoldenVectorsTest`.
7. **Pending-order push:** configure central ingest with `chainhub.url`, `chainhub.token`, and
   `coordinator.url` (see `config/sentry-ingest.properties.example`). `chainhub.token` must match
   the Worker's `STREAM_INGEST_TOKEN`.

## Deployment baseline
- As of 2026-06-25, `bean-sentry-api` was deployed from this worktree with CNT/DEX routes enabled.
  Public smoke checks on `https://sentry-api.kalxas.com` returned HTTP 200 with empty result sets for
  `/v1/dex/pools`, `/v1/dex/pairs`, `/v1/dex/volume`, `/v1/dex/trades`, `/v1/dex/ohlc`, and
  `/v1/cnt/tokens` on `network=preview`.
- ClickHouse schema has been applied on Box A. The CNT/DEX tables exist but currently have zero rows;
  the remaining production data step is the Box B settled-chain export/load/verify sequence above.

## Gated on external dependencies
- **Real-time mempool overlay (P4 live):** needs the **inbound mempool feed**, which is gated on the
  sentry inbound fix — **add the sentry anycast (`137.66.56.242` / `2a09:8280:1::12f:d029:0`) to the
  preprod relay path on `:3002`** (`x.zw3rkpool.com` is currently a single host; preview already works,
  mainnet is a trickle). See `sentry-mempool-capture-inbound` (memory). Mainnet inbound is documented
  and configured on `:3000` to match the registered ZW3RK relay path; preprod is `:3002`, preview is
  `:3001`.
  The Worker/DO side now accepts bearer-gated pending-order pushes at `/v1/stream/pending-order` and
  broadcasts unsequenced `pending_order` SSE/WS events. The Java decoder/pusher now fetches raw
  `TxBodySeen` bodies, runs `PendingOrderDetector`, and posts those events; the remaining gated piece is
  proving that path with live inbound mempool traffic.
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
- `make verify-rules` was re-run in this worktree: license headers and commit trailers passed; the only
  failure is the pre-existing tech-debt cadence gate, which reports 119 commits since the last sweep
  (threshold 50) and asks to record `1856` in `.tech-debt-baseline` after the ritual.
