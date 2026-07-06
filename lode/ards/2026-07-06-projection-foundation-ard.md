---
type: ARD
title: "Common projection foundation for CNT, DEX, token metadata, and sentry presentation"
status: "proposed"
version: "0.1.0"
created: "2026-07-06"
owner: "bean-index / kalxas sentry analytics"
product_area: "bean-index, CNT/DEX analytics, sentry.kalxas.com, ClickHouse"
---

# Common projection foundation for CNT, DEX, token metadata, and sentry presentation

## 1. Summary

Adopt a small common projection foundation for the analytics outputs that feed
`sentry.kalxas.com`: DEX pool/trade rows, CNT asset rows, token metadata rows,
mempool overlays, and the bounded presentation views the Cloudflare Worker
serves.

The goal is not to replace the existing ledger/index fold. The base fold already
has the right shape: decoded blocks become storage-neutral index mutations in
`BlockProjector.project`, and the live and from-genesis indexes consume those
mutations through different storage backends
([BlockProjector.java:40](../../bean-index/src/main/java/com/zw3rk/bean/index/BlockProjector.java#L40),
[InMemoryIndex.java:121](../../bean-index/src/main/java/com/zw3rk/bean/index/InMemoryIndex.java#L121),
[OffHeapIndex.java:64](../../bean-index/src/main/java/com/zw3rk/bean/index/OffHeapIndex.java#L64),
[OffHeapIndex.java:241](../../bean-index/src/main/java/com/zw3rk/bean/index/OffHeapIndex.java#L241)).

The missing piece is a common way for derived analytics modules to declare:

- their inputs: block stream, snapshot query, mempool event, or presentation SQL;
- their state and rollback policy;
- their output rows and ClickHouse table contract;
- their idempotency/replay semantics;
- their source/provenance claims, especially for token metadata.

## 2. Why now

The CNT/DEX/sentry surface now has several partially common shapes:

- DEX pool recognition and swap inference are already mostly shared
  ([Pools.java:48](../../bean-index/src/main/java/com/zw3rk/bean/index/dex/Pools.java#L48),
  [Swaps.java:33](../../bean-index/src/main/java/com/zw3rk/bean/index/dex/Swaps.java#L33)).
- Live DEX trackers and ClickHouse DEX export still duplicate the same stateful
  fold shape with different packaging
  ([DexTradeTracker.java:142](../../bean-index/src/main/java/com/zw3rk/bean/index/dex/DexTradeTracker.java#L142),
  [DexCntEnricher.java:105](../../bean-index/src/main/java/com/zw3rk/bean/index/dex/DexCntEnricher.java#L105)).
- CNT export is not a block fold. It is a snapshot projection over `QueryIndex`
  and the off-heap match/supply stores
  ([CntDexExportMain.java:572](../../bean-index/src/main/java/com/zw3rk/bean/index/CntDexExportMain.java#L572),
  [CntDexExportMain.java:615](../../bean-index/src/main/java/com/zw3rk/bean/index/CntDexExportMain.java#L615)).
- Bean-index can serve CIP-25/CIP-68/CIP-26 metadata through its
  Cardanoscan-compatible API, but public sentry CNT rows currently carry only
  CIP-26 registry fields
  ([ScanAssetApi.java:118](../../bean-index/src/main/java/com/zw3rk/bean/index/http/scan/ScanAssetApi.java#L118),
  [CntAssetRows.java:54](../../bean-index/src/main/java/com/zw3rk/bean/index/cnt/CntAssetRows.java#L54)).
- The ClickHouse schema and renderer now agree that public `cnt_asset.name` is
  a CIP-26 registry field; CIP-25/CIP-68 public sentry claims require explicit
  source-bearing metadata rows
  ([schema.sql:492](../../config/sentry-clickhouse/schema.sql#L492),
  [CntAssetRows.java:54](../../bean-index/src/main/java/com/zw3rk/bean/index/cnt/CntAssetRows.java#L54)).
- The public Worker must stay responsive by keeping queries bounded, scoped, and
  cacheable. DEX pair pricing already avoids a whole-table `cnt_asset` scan by
  looking up only pair assets
  ([panels.ts:264](../../cloud/sentry-api-cf/src/panels.ts#L264),
  [panels.ts:285](../../cloud/sentry-api-cf/src/panels.ts#L285)).

Without a common projection contract, each new decoder/backfill/presentation
feature risks adding another one-off path, another schema/comment mismatch, or
another expensive request-time join.

## 3. Ground truth in current code

| Area | Current shape | Source anchors |
|---|---|---|
| Base chain index | Decode block -> `IndexMutation` list -> live rollback-aware or off-heap forward-only index. This is already a common fold and should not be rewritten. | [BlockProjector.java:40](../../bean-index/src/main/java/com/zw3rk/bean/index/BlockProjector.java#L40), [IndexIngestor.java:50](../../bean-index/src/main/java/com/zw3rk/bean/index/ingest/IndexIngestor.java#L50) |
| DEX recognizers | `DexDef` is stateless identification/decoding; `DexRegistry.mainnet()` wires Minswap V1/V2, SundaeSwap V3, and WingRiders V2. | [DexDef.java:28](../../bean-index/src/main/java/com/zw3rk/bean/index/dex/DexDef.java#L28), [DexRegistry.java:37](../../bean-index/src/main/java/com/zw3rk/bean/index/dex/DexRegistry.java#L37) |
| DEX shared extraction | `Pools.latestPerPool` decodes latest pool state per touched pool; `Swaps.fromDelta` infers AMM swaps from reserve deltas. | [Pools.java:48](../../bean-index/src/main/java/com/zw3rk/bean/index/dex/Pools.java#L48), [Swaps.java:33](../../bean-index/src/main/java/com/zw3rk/bean/index/dex/Swaps.java#L33) |
| DEX live state | `DexPoolTracker` and `DexTradeTracker` are rollback-aware folds over `ChainEventBus`, with snapshots that deliberately exclude undo logs. | [DexPoolTracker.java:38](../../bean-index/src/main/java/com/zw3rk/bean/index/dex/DexPoolTracker.java#L38), [DexTradeTracker.java:42](../../bean-index/src/main/java/com/zw3rk/bean/index/dex/DexTradeTracker.java#L42) |
| DEX export state | `DexCntEnricher` is forward-only and emits JSONEachRow row strings for `dex_pool_state`, `dex_swap`, and `dex_orderbook_fill`. | [DexCntEnricher.java:35](../../bean-index/src/main/java/com/zw3rk/bean/index/dex/DexCntEnricher.java#L35), [DexCntEnricher.java:173](../../bean-index/src/main/java/com/zw3rk/bean/index/dex/DexCntEnricher.java#L173) |
| Context-only DEXes | SundaeSwap V3 can require spent-output context from `QueryIndex`; context decoders must remain fail-closed. | [DexDef.java:44](../../bean-index/src/main/java/com/zw3rk/bean/index/dex/DexDef.java#L44), [SundaeSwapV3ContextTradeDecoder.java:45](../../bean-index/src/main/java/com/zw3rk/bean/index/dex/SundaeSwapV3ContextTradeDecoder.java#L45) |
| CNT export | `cnt_asset` rows are generated by `CntDexExportMain`, not live sentry ingest; off-heap export enumerates positive supplies and recomputes holder counts from unspent matches. | [CntDexExportMain.java:192](../../bean-index/src/main/java/com/zw3rk/bean/index/CntDexExportMain.java#L192), [CntDexExportMain.java:602](../../bean-index/src/main/java/com/zw3rk/bean/index/CntDexExportMain.java#L602) |
| CNT metadata in public sentry | `CntAssetRows` looks up `Cip26Registry` only. Missing registry data gives `ticker=""`, `name=""`, and `decimals=0`. | [CntAssetRows.java:47](../../bean-index/src/main/java/com/zw3rk/bean/index/cnt/CntAssetRows.java#L47), [CntDexExportMain.java:541](../../bean-index/src/main/java/com/zw3rk/bean/index/CntDexExportMain.java#L541) |
| CIP-25 | `AssetMetadataProjection` folds mint-time CIP-25 label 721 metadata, latest positive mint wins, rollback-aware, not persisted for snapshot bootstrap. | [AssetMetadataProjection.java:31](../../bean-index/src/main/java/com/zw3rk/bean/index/AssetMetadataProjection.java#L31), [AssetMetadataProjection.java:55](../../bean-index/src/main/java/com/zw3rk/bean/index/AssetMetadataProjection.java#L55) |
| CIP-68 | `Cip68.resolve` reads the current reference NFT UTxO inline datum, so metadata is mutable/current-state, not mint-time. | [Cip68.java:27](../../bean-index/src/main/java/com/zw3rk/bean/index/cnt/Cip68.java#L27), [Cip68.java:83](../../bean-index/src/main/java/com/zw3rk/bean/index/cnt/Cip68.java#L83) |
| Bean asset API metadata | `ScanAssetApi` merges CIP-25 or CIP-68 with optional CIP-26 gap filling and emits a `source` tag. | [ScanAssetApi.java:118](../../bean-index/src/main/java/com/zw3rk/bean/index/http/scan/ScanAssetApi.java#L118), [ScanAssetApi.java:185](../../bean-index/src/main/java/com/zw3rk/bean/index/http/scan/ScanAssetApi.java#L185) |
| Public Worker DEX/CNT presentation | DEX/CNT routes query ClickHouse derived tables and add labels in the Worker; CNT labels prefer `ticker`, then `name`, then decoded asset name. | [panels.ts:228](../../cloud/sentry-api-cf/src/panels.ts#L228), [panels.ts:399](../../cloud/sentry-api-cf/src/panels.ts#L399), [asset-label.ts:84](../../cloud/sentry-api-cf/src/asset-label.ts#L84) |
| Chain ticker attribution | Block stream ticker attribution is joined into the chain window, so blocks outside the top-100 pool panel can still be labelled. | [chain-sql.ts:47](../../cloud/sentry-api-cf/src/chain-sql.ts#L47) |

## 4. Requirements

### R1. Preserve the base index fold

The projection foundation must sit outside `BlockProjector` and the core
`QueryIndex` contract unless a later ADR explicitly changes those layers.
`BlockProjector.project` is the storage-neutral ledger/index fold; analytics
projections should consume `IngestBlock`, `ChainEvent`, or `QueryIndex` outputs
rather than changing the base mutation model.

### R2. Support more than one projection shape

The common foundation must model at least four shapes:

1. `BlockFoldProjection`: consumes ordered blocks or chain events, optionally
   keeps accumulator state, optionally supports rollback.
2. `SnapshotProjection`: reads a `QueryIndex` or off-heap stores and emits a
   point-in-time table, as CNT export does today.
3. `MempoolProjection`: consumes pending transaction/body events and emits
   overlay rows that are separate from settled-chain rows.
4. `PresentationView`: defines bounded query/view contracts for the Worker and
   ClickHouse, without hiding request-time cost.

Trying to force CNT holder counts or CIP-68 current-reference metadata into the
same interface as reserve-delta DEX swaps would be incorrect.

### R3. Make table contracts first-class

Each projection module must declare:

- target table name(s);
- primary/order key;
- replay semantics: replacing, append-only, staged reload, or explicit dedupe;
- required columns and JSONEachRow field names;
- nullable/default behavior;
- source/provenance fields when data can come from multiple standards.

This is required because `dex_pool_state` is replacing/latest-per-pool,
`dex_swap` is append-only, and `cnt_asset` is replacing/latest-per-asset
([schema.sql:383](../../config/sentry-clickhouse/schema.sql#L383),
[schema.sql:412](../../config/sentry-clickhouse/schema.sql#L412),
[schema.sql:480](../../config/sentry-clickhouse/schema.sql#L480)).

### R4. Keep DEX safety semantics

The foundation must preserve existing DEX safety gates:

- registry is network-aware and currently mainnet-only
  ([DexRegistry.java:59](../../bean-index/src/main/java/com/zw3rk/bean/index/dex/DexRegistry.java#L59));
- pool ids are DEX-local keys, not globally unique token ids
  ([PoolState.java:78](../../bean-index/src/main/java/com/zw3rk/bean/index/dex/PoolState.java#L78));
- context-only DEXes must not emit reserve-delta trades
  ([DexDef.java:44](../../bean-index/src/main/java/com/zw3rk/bean/index/dex/DexDef.java#L44));
- malformed optional context decoders fail closed
  ([DexCntEnricher.java:142](../../bean-index/src/main/java/com/zw3rk/bean/index/dex/DexCntEnricher.java#L142)).

### R5. Make token metadata provenance explicit

Do not silently mix CIP-25, CIP-68, and CIP-26 into `cnt_asset.name` without a
source field. Today public sentry `cnt_asset` is CIP-26-only for metadata
fields, despite the schema comment claiming broader coverage
([CntAssetRows.java:54](../../bean-index/src/main/java/com/zw3rk/bean/index/cnt/CntAssetRows.java#L54),
[schema.sql:492](../../config/sentry-clickhouse/schema.sql#L492)).

The target shape should either:

- correct `cnt_asset` to document it as CIP-26 registry metadata only; or
- add explicit metadata rows/columns with source/provenance, such as
  `source`, `metadata_sources`, `name_source`, `ticker_source`,
  `decimals_source`, and `logo_source`.

The implemented shape is a separate `sentry.cnt_asset_metadata` table plus
bounded Worker CNT routes that join metadata only for the selected token/page.
Public CIP-25/CIP-68 claims still require the table to be staged in operator
ClickHouse, the Worker change to be deployed, and public smoke evidence to be
archived.

### R6. Reuse Bean's existing merge policy where possible

`ScanAssetApi` already expresses a practical merge policy:

- CIP-25 and CIP-68 are treated as mutually exclusive on-chain sources for the
  flat Cardanoscan-compatible `metadata` object;
- CIP-26 fills gaps such as ticker, decimals, logo, and URL;
- a compact `source` tag records contributing standards
  ([ScanAssetApi.java:118](../../bean-index/src/main/java/com/zw3rk/bean/index/http/scan/ScanAssetApi.java#L118),
  [ScanAssetApi.java:189](../../bean-index/src/main/java/com/zw3rk/bean/index/http/scan/ScanAssetApi.java#L189)).

The projection plan should extract or mirror that policy, then explicitly decide
whether the public sentry API keeps a flat merged object, exposes nested
per-source objects, or exposes both.

### R7. Preserve Worker responsiveness

Request-time Worker paths must remain bounded:

- network-scoped queries;
- time windows for append-only swap scans;
- pair-asset-only metadata joins rather than whole `cnt_asset` scans;
- small edge-cache TTLs for REST responses;
- no heavy CNT/DEX metadata payload added to the live block stream bundle.

Current code already contains these constraints
([panels.ts:11](../../cloud/sentry-api-cf/src/panels.ts#L11),
[panels.ts:285](../../cloud/sentry-api-cf/src/panels.ts#L285),
[panels.ts:322](../../cloud/sentry-api-cf/src/panels.ts#L322)).

### R8. Test schema, rows, and presentation together

Each projection must have tests that pin:

- generated JSONEachRow fields;
- table/schema column expectations;
- replay behavior;
- public Worker SQL shape;
- label/metadata fallback behavior;
- negative/fail-closed behavior.

Existing tests already pin slices of this, e.g. CIP-26-only CNT row behavior
([CntAssetRowsTest.java:32](../../bean-index/src/test/java/com/zw3rk/bean/index/cnt/CntAssetRowsTest.java#L32)),
Bean CIP-25/CIP-68 asset metadata
([ScanAssetMetadataTest.java:111](../../bean-index/src/test/java/com/zw3rk/bean/index/http/ScanAssetMetadataTest.java#L111)),
and Worker CNT/DEX labels
([worker-cnt-dex-label.test.ts:497](../../cloud/sentry-api-cf/test/worker-cnt-dex-label.test.ts#L497)).

## 5. Proposed architecture

### 5.1 Minimal projection contracts

Introduce a small package such as
`bean-index/src/main/java/com/zw3rk/bean/index/projection/` with:

- `ProjectionModule`: name, network scope, tables, dependencies, and feature
  flags.
- `ProjectionContext`: network, optional `QueryIndex`, clock, registry/context
  providers, and row sink.
- `ProjectionRow`: table name plus structured fields or JSONEachRow bytes.
- `TableSpec`: target table, key, replay mode, and required columns.
- `ProjectionSink`: accepts `ProjectionRow`; adapters write JSONEachRow,
  directory files, staged ClickHouse loads, or direct ClickHouse appends.
- `ProjectionRunner`: runs ordered blocks, chain events, or snapshots through a
  module while keeping verification hooks visible.

Do not start with a large framework. Start by wrapping `DexCntEnricher` and
`CntAssetRows` without changing row output, then extract only the common seams
that tests prove are duplicated.

### 5.2 Projection categories

Use explicit categories rather than one overloaded interface:

| Category | First modules |
|---|---|
| `BlockFoldProjection` | DEX pool/trade export, CIP-25 metadata export, future order-book fills |
| `RollbackAwareBlockProjection` | live DEX pool/trade trackers, live asset metadata tracker if persisted |
| `SnapshotProjection` | CNT asset/supply/holder export, CIP-68 current-reference export |
| `MempoolProjection` | pending order detector and mempool body overlays |
| `PresentationView` | Worker SQL and ClickHouse views used by `sentry.kalxas.com` |

### 5.3 DEX migration shape

Extract a shared DEX block step that returns:

- touched `PoolState` rows;
- context-decoded `DexTrade` rows;
- reserve-delta `DexTrade` rows;
- `DexOrderBookFill` rows;
- state updates required for previous-pool tracking.

Then adapt it to:

- forward-only export rows in `DexCntEnricher`;
- rollback-aware live state in `DexTradeTracker`;
- latest-pool state in `DexPoolTracker`;
- optimized backfill paths such as `SundaeV3FastBackfill`, without pretending
  the optimized scan is the general path.

### 5.4 CNT and metadata shape

Keep `cnt_asset` as the stable token fact table:

- supply;
- holder count;
- first mint slot;
- fingerprint;
- basic CIP-26 compatibility fields during migration.

Add a metadata projection/table for provenance-bearing fields:

- `network`;
- `policy_id`;
- `asset_name`;
- `source`: compact contributing tags such as `cip25`, `cip68`, `cip26`, or
  `cip68+cip26`;
- `name`, `ticker`, `decimals`, `description`, `image`, `media_type`, `url`,
  `logo`, and raw/source-specific JSON when needed;
- `slot_no`/`block_no`/`tx_id` for on-chain provenance where available;
- `reference_tx_id`/`reference_index` or equivalent for CIP-68 current UTxO
  provenance;
- `updated_at`.

Expose either an enriched view or bounded Worker join that reuses Bean's merge
policy while keeping source fields available for debugging.

### 5.5 Presentation shape

The Worker should remain a presentation layer over precomputed rows. It should:

- keep DEX asset labels derived from raw asset ids, as today
  ([asset-label.ts:105](../../cloud/sentry-api-cf/src/asset-label.ts#L105));
- use CNT metadata for CNT token labels and DEX decimal adjustment only through
  bounded point lookups or precomputed views;
- avoid loading a full token registry ahead of time into the Worker;
- keep block producer ticker attribution inside the chain window query, not a
  top-N side panel dependency
  ([chain-sql.ts:47](../../cloud/sentry-api-cf/src/chain-sql.ts#L47)).

## 6. Non-goals

- Do not redesign `BlockProjector`, `QueryIndex`, `InMemoryIndex`, or
  `OffHeapIndex` as part of this work.
- Do not implement every future DEX decoder as part of the foundation.
- Do not make request-time Worker joins heavier to compensate for missing
  projection rows.
- Do not claim CIP-68 decimals until code parses and exports a decimals field.
  `Cip68Metadata` currently exposes common string fields plus raw properties,
  not a first-class decimals accessor
  ([Cip68Metadata.java:34](../../bean-index/src/main/java/com/zw3rk/bean/index/cnt/Cip68Metadata.java#L34)).
- Do not collapse `dex_swap` and `dex_orderbook_fill` into one table without a
  separate decision. They represent different proof models today
  ([schema.sql:446](../../config/sentry-clickhouse/schema.sql#L446)).

## 7. Critical mismatches fixed or still open

1. Fixed in this branch: `cnt_asset.name` no longer overclaims CIP-25/CIP-68
   coverage. Code writes CIP-26 only; future broader coverage still needs
   explicit metadata fields before public claims.
2. Fixed in this branch: the Koios parity manifest no longer says `cnt_asset`
   carries CIP-26 `logo`; schema and Worker SQL still do not include `logo`
   ([koios-parity-manifest.ts:338](../../cloud/sentry-api-cf/test/koios-parity-manifest.ts#L338),
   [panels.ts:402](../../cloud/sentry-api-cf/src/panels.ts#L402)).
3. Raw `CntDexExportMain` warns when `--cip26-dir` is missing and writes
   degraded rows; the stricter fail-closed behavior lives in the reload wrapper,
   not the exporter itself
   ([CntDexExportMain.java:541](../../bean-index/src/main/java/com/zw3rk/bean/index/CntDexExportMain.java#L541)).
4. The first sentry metadata row shape now follows the flat `ScanAssetApi`
   policy: CIP-25 and CIP-68 are mutually exclusive on-chain sources, CIP-26
   fills gaps, and compact source tags plus per-field source columns preserve
   provenance. Nested per-source public rows remain a future design option.
5. Order-book fill decoders are modeled in `DexCntEnricher`, but
   `CntDexExportMain` currently wires `contextOrderBookFillDecoders` to `none()`
   ([CntDexExportMain.java:99](../../bean-index/src/main/java/com/zw3rk/bean/index/CntDexExportMain.java#L99)).
6. `SundaeV3FastBackfill` is a special optimized path, not the general DEX fold.
   It must either be wrapped as a specialized projection runner or documented as
   an exception.

## 8. Operator guard status

The PF-31/PF-61 operator-documentation slice now has a dedicated runbook and a
read-only guard script:

- [projection-foundation-reload-guard.md](../runbooks/projection-foundation-reload-guard.md)
  lists the current DEX backfill, CNT snapshot reload, opt-in metadata export
  checks, route timing checks, public smoke probes, and rollback steps.
- `scripts/projection-foundation-guard.sh` executes the row-count, key-coverage,
  duplicate append-only row, optional metadata source-count, missing-decimals,
  route cost, and public smoke checks without mutating ClickHouse or Worker
  state.
- [2026-07-06-projection-foundation-operator-guard.md](../handoff/2026-07-06-projection-foundation-operator-guard.md)
  records that PF-62/PF-63 remain blocked because no staging/operator evidence
  was available in this session.

## 9. Acceptance criteria

This ARD is satisfied when:

- the implementation plan in
  [projection-foundation-and-token-metadata.md](../plan/projection-foundation-and-token-metadata.md)
  has landed through its phase gates;
- every public sentry metadata claim is backed by a row, schema, and test;
- DEX export and live DEX trackers share the common tested DEX step or document
  a deliberate divergence;
- CNT export is represented as a snapshot projection, not forced into an
  inappropriate block-fold abstraction;
- Worker queries remain bounded and source-reviewed for responsiveness;
- operator reload/backfill runbooks include staging checks before public claims
  are changed.
