---
type: Plan
title: "Projection foundation and token metadata implementation plan"
status: "proposed"
created: "2026-07-06"
owner: "bean-index / kalxas sentry analytics"
depends_on:
  - "../ards/2026-07-06-projection-foundation-ard.md"
---

# Projection foundation and token metadata implementation plan

This plan implements the architecture requirements in
[2026-07-06-projection-foundation-ard.md](../ards/2026-07-06-projection-foundation-ard.md).
It is intentionally stepwise: first correct claims and tests, then introduce
small contracts, then migrate DEX/CNT/metadata/presentation one slice at a time.

## 1. Current-state review

### 1.1 What is already common

- Base chain indexing already has the standard fold shape:
  `IngestBlock -> IndexMutation* -> index backend`
  ([BlockProjector.java:40](../../bean-index/src/main/java/com/zw3rk/bean/index/BlockProjector.java#L40),
  [InMemoryIndex.java:121](../../bean-index/src/main/java/com/zw3rk/bean/index/InMemoryIndex.java#L121),
  [OffHeapIndex.java:241](../../bean-index/src/main/java/com/zw3rk/bean/index/OffHeapIndex.java#L241)).
- `IndexIngestor` is the common live/backfill entrypoint and publishes events to
  projection subscribers only after the index mutation has applied
  ([IndexIngestor.java:50](../../bean-index/src/main/java/com/zw3rk/bean/index/ingest/IndexIngestor.java#L50)).
- DEX recognizers are stateless and registry driven
  ([DexDef.java:28](../../bean-index/src/main/java/com/zw3rk/bean/index/dex/DexDef.java#L28),
  [DexRegistry.java:37](../../bean-index/src/main/java/com/zw3rk/bean/index/dex/DexRegistry.java#L37)).
- DEX pool extraction and AMM swap inference are shared helpers today
  ([Pools.java:48](../../bean-index/src/main/java/com/zw3rk/bean/index/dex/Pools.java#L48),
  [Swaps.java:33](../../bean-index/src/main/java/com/zw3rk/bean/index/dex/Swaps.java#L33)).

### 1.2 What is not common yet

- `DexTradeTracker` and `DexCntEnricher` both perform "context trades first,
  reserve-delta trades second, dedupe per block", but one is rollback-aware and
  one is forward-only export
  ([DexTradeTracker.java:149](../../bean-index/src/main/java/com/zw3rk/bean/index/dex/DexTradeTracker.java#L149),
  [DexCntEnricher.java:105](../../bean-index/src/main/java/com/zw3rk/bean/index/dex/DexCntEnricher.java#L105)).
- `CntDexExportMain` mixes DEX block backfill, CNT snapshot export, direct
  ClickHouse/JSONEachRow sink selection, and CIP-26 registry loading in one
  command
  ([CntDexExportMain.java:102](../../bean-index/src/main/java/com/zw3rk/bean/index/CntDexExportMain.java#L102),
  [CntDexExportMain.java:751](../../bean-index/src/main/java/com/zw3rk/bean/index/CntDexExportMain.java#L751)).
- CNT rows are snapshot output, not block fold output. Off-heap export enumerates
  positive supplies, recomputes holder counts, and emits one row per current
  asset
  ([CntDexExportMain.java:572](../../bean-index/src/main/java/com/zw3rk/bean/index/CntDexExportMain.java#L572),
  [CntDexExportMain.java:615](../../bean-index/src/main/java/com/zw3rk/bean/index/CntDexExportMain.java#L615)).
- Bean-index asset metadata and public sentry CNT metadata are different
  products today. Bean-index can merge CIP-25/CIP-68/CIP-26 for asset pages;
  sentry `cnt_asset` rows use CIP-26 only
  ([ScanAssetApi.java:118](../../bean-index/src/main/java/com/zw3rk/bean/index/http/scan/ScanAssetApi.java#L118),
  [CntAssetRows.java:54](../../bean-index/src/main/java/com/zw3rk/bean/index/cnt/CntAssetRows.java#L54)).

### 1.3 Critical mismatches fixed or still open

| ID | State | Evidence | Required action |
|---|---|---|---|
| M1 | Fixed in branch: `cnt_asset.name` is documented as CIP-26-only, matching current row rendering. | [schema.sql:492](../../config/sentry-clickhouse/schema.sql#L492), [CntAssetRows.java:54](../../bean-index/src/main/java/com/zw3rk/bean/index/cnt/CntAssetRows.java#L54) | Keep broader CIP-25/CIP-68 claims behind explicit source-bearing metadata rows. |
| M2 | Fixed in branch: Koios manifest no longer says `cnt_asset` carries `logo`; schema and Worker still do not. | [koios-parity-manifest.ts:338](../../cloud/sentry-api-cf/test/koios-parity-manifest.ts#L338), [panels.ts:402](../../cloud/sentry-api-cf/src/panels.ts#L402) | Add `logo` only in an explicit metadata table/view with tests, not by overloading `cnt_asset`. |
| M3 | Fixed in branch: docs distinguish raw CNT exporter degraded rows from reload-wrapper fail-closed promotion. | [CntDexExportMain.java:541](../../bean-index/src/main/java/com/zw3rk/bean/index/CntDexExportMain.java#L541), [CntDexExportMainTest.java:96](../../bean-index/src/test/java/com/zw3rk/bean/index/CntDexExportMainTest.java#L96) | Keep reload wrapper as the production guard. |
| M4 | Fixed locally: CIP-25/CIP-68 metadata can be exported to `sentry.cnt_asset_metadata` and bounded CNT routes can read it, but public claims still need staged rows plus deployed-route smoke evidence. | [AssetMetadataProjection.java:49](../../bean-index/src/main/java/com/zw3rk/bean/index/AssetMetadataProjection.java#L49), [Cip68.java:83](../../bean-index/src/main/java/com/zw3rk/bean/index/cnt/Cip68.java#L83), [panels.ts:400](../../cloud/sentry-api-cf/src/panels.ts#L400) | Keep production claims blocked until PF-62/PF-63 evidence exists. |
| M5 | DEX order-book fill table/row renderer exists, but exporter wires order-book fill decoders to `none()`. | [DexCntEnricher.java:221](../../bean-index/src/main/java/com/zw3rk/bean/index/dex/DexCntEnricher.java#L221), [CntDexExportMain.java:99](../../bean-index/src/main/java/com/zw3rk/bean/index/CntDexExportMain.java#L99) | Track as decoder/backfill work, not completed projection capability. |
| M6 | Worker responsiveness depends on bounded query patterns that must not regress. | [panels.ts:285](../../cloud/sentry-api-cf/src/panels.ts#L285), [chain-sql.ts:47](../../cloud/sentry-api-cf/src/chain-sql.ts#L47) | Include SQL shape tests before adding metadata joins. |

## 2. Dependency graph

```
PF-00 -> PF-01 -> PF-02
PF-01 -> PF-10 -> PF-11 -> PF-12 -> PF-13
PF-10/PF-11/PF-12 -> PF-20 -> PF-21 -> PF-22
PF-10/PF-11/PF-12 -> PF-30 -> PF-31
PF-02/PF-10/PF-30 -> PF-40 -> PF-41 -> PF-42 -> PF-43
PF-43 -> PF-50 -> PF-51
PF-20/PF-30/PF-43/PF-50 -> PF-60 -> PF-61 -> PF-62 -> PF-63
```

Parallelizable lanes after PF-13:

- DEX migration: PF-20 to PF-22.
- CNT snapshot projection: PF-30 to PF-31.
- Metadata resolver/schema design: PF-40 to PF-43.
- Worker presentation: PF-50 to PF-51 is locally complete; public acceptance
  remains gated by PF-62/PF-63 evidence.

## 3. Work packages

### PF-00 - Ratify the requirements baseline

Status: partially complete in branch.

Depends on: none.

Todos:

- [ ] Read the ARD and this plan before implementation.
- [ ] Confirm branch/worktree state and run `make` for the menu per repo
  guidance.
- [ ] Confirm no implementation starts on `master`; use a feature worktree.
- [ ] Record any scope change in the ARD before changing code.

Acceptance:

- The implementation branch links to this plan.
- Any rejected requirement is explicitly amended, not silently ignored.

### PF-01 - Add projection contract tests before framework code

Status: proposed.

Depends on: PF-00.

Source anchors:

- Existing row tests:
  [CntAssetRowsTest.java:32](../../bean-index/src/test/java/com/zw3rk/bean/index/cnt/CntAssetRowsTest.java#L32).
- Existing Scan metadata tests:
  [ScanAssetMetadataTest.java:111](../../bean-index/src/test/java/com/zw3rk/bean/index/http/ScanAssetMetadataTest.java#L111).
- Existing Worker SQL/label tests:
  [worker-cnt-dex-label.test.ts:497](../../cloud/sentry-api-cf/test/worker-cnt-dex-label.test.ts#L497).

Todos:

- [x] Add a small schema/row contract test utility for projection tables.
- [x] Pin current `dex_pool_state`, `dex_swap`, `dex_orderbook_fill`, and
  `cnt_asset` JSONEachRow output before refactoring.
- [x] Add negative tests for missing token registry metadata: rows are degraded,
  not absent, unless production reload wrapper blocks publication.
- [x] Add a Worker SQL shape test that fails if DEX pair pricing scans all of
  `cnt_asset` instead of joining only pair assets.

Acceptance:

- Tests fail if a row drops a column, changes a default, or makes broad metadata
  claims without row support.

### PF-02 - Correct source claims before adding capabilities

Status: complete for claim-correction slice; broader metadata rows remain PF-40/PF-43.

Depends on: PF-01.

Todos:

- [x] Correct `config/sentry-clickhouse/schema.sql` comment for
  `cnt_asset.name`: current code is CIP-26-only unless/until metadata rows land.
- [x] Correct `cloud/sentry-api-cf/test/koios-parity-manifest.ts` so it does not
  claim `logo` in `cnt_asset` before schema support.
- [x] Audit `bean-index/README.md` and related runbooks for "fail-closed"
  wording. Distinguish raw exporter warning behavior from production reload
  wrapper refusal.
- [x] Add a short note near the DEX public-coverage docs that order-book fill
  rows are modeled but decoders are currently not wired by the exporter.

Acceptance:

- Documentation/test manifests no longer overclaim public sentry metadata or
  DEX fill support.

### PF-10 - Introduce minimal projection contracts

Status: partially complete in branch.

Depends on: PF-01.

Todos:

- [x] Create a `projection` package with minimal value types:
  `ProjectionRow`, `TableSpec`, `ReplayMode`, and `ProjectionContext`.
- [x] Add `ProjectionSink` adapters over existing `JsonEachRowSinks.RowSink`.
- [x] Keep JSONEachRow rendering compatible with current output. No behavior
  changes in this task.
- [x] Add unit tests for table name routing, field preservation, escaping, and
  replay mode metadata.

Acceptance:

- Existing exporter tests still pass.
- New contracts do not require DEX/CNT code to inherit from a large base class.

### PF-11 - Add projection runners for block fold and snapshot projections

Status: proposed.

Depends on: PF-10.

Todos:

- [ ] Add a `BlockFoldProjection` runner for ordered `IngestBlock` streams.
- [ ] Add a `SnapshotProjection` runner for `QueryIndex`/off-heap read passes.
- [ ] Model rollback support explicitly instead of assuming every projection has
  undo logs.
- [ ] Add tests showing a block-fold projection and snapshot projection can
  write rows to the same sink abstraction.

Acceptance:

- DEX can be represented as block-fold output.
- CNT can be represented as snapshot output without fake per-block state.

### PF-12 - Add table specs for existing public analytics tables

Status: complete in branch.

Depends on: PF-10.

Todos:

- [x] Define `TableSpec` for `dex_pool_state` as replacing/latest-per-pool.
- [x] Define `TableSpec` for `dex_swap` as append-only, with replay/dedupe
  requirements called out.
- [x] Define `TableSpec` for `dex_orderbook_fill` as append-only fills.
- [x] Define `TableSpec` for `cnt_asset` as replacing/latest-per-asset.
- [x] Add tests comparing specs to `config/sentry-clickhouse/schema.sql` enough
  to catch missing required columns.

Acceptance:

- A future projection cannot emit to a public table without naming its replay
  semantics.

### PF-13 - Wire existing exporters through the sink abstraction only

Status: complete for `CntDexExportMain` compatibility wiring and local
source-bearing metadata output; public enriched metadata acceptance is tracked
by PF-43/PF-50 plus PF-62/PF-63 evidence.

Depends on: PF-10, PF-11, PF-12.

Todos:

- [x] Route `CntDexExportMain` writes through `ProjectionSink` while preserving
  current CLI behavior.
- [x] Do not yet extract DEX/CNT logic; this is a mechanical compatibility step.
- [x] Verify directory behavior and the `ProjectionSink.rowSink` adapter path
  against current tests. Direct ClickHouse behavior remains unchanged through
  the same `JsonEachRowSinks.RowSink` adapter boundary.

Acceptance:

- No JSONEachRow output change.
- Existing `--out-dir`, `--clickhouse`, and `--clickhouse-append` behavior is
  unchanged.

### PF-20 - Extract the shared DEX block step

Status: proposed.

Depends on: PF-13.

Source anchors:

- [Pools.java:48](../../bean-index/src/main/java/com/zw3rk/bean/index/dex/Pools.java#L48)
- [DexTradeTracker.java:149](../../bean-index/src/main/java/com/zw3rk/bean/index/dex/DexTradeTracker.java#L149)
- [DexCntEnricher.java:105](../../bean-index/src/main/java/com/zw3rk/bean/index/dex/DexCntEnricher.java#L105)

Todos:

- [ ] Extract a tested DEX step that returns touched pools, context trades,
  reserve-delta trades, order-book fills, and state updates.
- [ ] Preserve context-only DEX behavior: no reserve-delta fallback for those
  DEXes.
- [ ] Preserve fail-closed context decoder behavior.
- [ ] Add a regression test proving live and export paths dedupe the same trade
  key for a block.

Acceptance:

- `DexTradeTracker` and `DexCntEnricher` use the same DEX step for trade
  derivation or document a deliberate, tested divergence.

### PF-21 - Adapt DEX live trackers and export to projection contracts

Status: proposed.

Depends on: PF-20.

Todos:

- [ ] Wrap `DexCntEnricher` as a `BlockFoldProjection`.
- [ ] Keep `DexPoolTracker` rollback-aware with the same snapshot/restore
  behavior.
- [ ] Keep `DexTradeTracker` rollback-aware and bounded recent-trade behavior.
- [ ] Add tests for rollback semantics distinct from forward-only export.

Acceptance:

- Live state and export state are not conflated.
- Snapshot restore still starts a fresh undo journal.

### PF-22 - Normalize DEX replay/idempotency paths

Status: proposed.

Depends on: PF-21.

Todos:

- [ ] Define stable row keys for pool state, swaps, and order-book fills in the
  table specs.
- [ ] Review `SundaeV3FastBackfill` as an optimized projection runner or
  documented exception.
- [ ] Review DEX-specific load scripts so staged load/dedupe behavior matches
  table specs.
- [ ] Add a test or documented guard for append-only replay duplication in
  `dex_swap`.

Acceptance:

- Backfill/reload operators can tell whether a table is safe to replay directly,
  needs staging, or needs truncation/replacement.

### PF-30 - Wrap CNT export as a snapshot projection

Status: proposed.

Depends on: PF-13.

Source anchors:

- [CntDexExportMain.java:572](../../bean-index/src/main/java/com/zw3rk/bean/index/CntDexExportMain.java#L572)
- [CntDexExportMain.java:615](../../bean-index/src/main/java/com/zw3rk/bean/index/CntDexExportMain.java#L615)
- [CntAssetRows.java:47](../../bean-index/src/main/java/com/zw3rk/bean/index/cnt/CntAssetRows.java#L47)

Todos:

- [ ] Create `CntAssetSnapshotProjection` or equivalent.
- [ ] Move positive-supply enumeration and holder-count computation behind the
  snapshot projection boundary.
- [ ] Keep holder-count work-dir lifecycle and cleanup behavior.
- [ ] Keep CIP-26 registry lookup behavior unchanged until metadata projection
  lands.

Acceptance:

- CNT rows are explicitly documented and tested as snapshot output.
- Current public row shape remains compatible.

### PF-31 - Strengthen CNT operational guards

Status: operator runbook/script guard slice complete; full PF-31 still depends
on PF-30 naming CNT as a snapshot projection.

Depends on: PF-30.

Todos:

- [x] Move production "fail closed on zero registry metadata" language to the
  reload wrapper/runbook level, where that behavior exists. The current public
  path is `scripts/cip26-cnt-reload.sh`; raw/degraded export is documented as a
  local-only mode in
  [projection-foundation-reload-guard.md](../runbooks/projection-foundation-reload-guard.md).
- [x] Add tests or script checks for staged `cnt_asset` reload invariants:
  nonzero metadata where expected, no core-field mismatch, public label audit.
  Existing reload checks cover stage row/key/core-field invariants, and
  `scripts/projection-foundation-guard.sh` adds read-only row-count, key
  coverage, duplicate append-only row, public route timing, and optional
  metadata-source guards.
- [x] Keep raw exporter usable for deterministic local/degraded exports. The
  runbook keeps `REQUIRE_CIP26_METADATA=0` scoped to `--export-only` local
  diagnosis and explicitly forbids copying degraded output into public
  `sentry.cnt_asset`.

Acceptance:

- Operators can run degraded exports deliberately, but public reloads keep their
  existing guardrails.

### PF-40 - Extract token metadata resolver policy

Status: complete for the flat merged-row policy used by local projection rows;
nested per-source public rows remain a future design if needed.

Depends on: PF-02, PF-10, PF-30.

Source anchors:

- [ScanAssetApi.java:118](../../bean-index/src/main/java/com/zw3rk/bean/index/http/scan/ScanAssetApi.java#L118)
- [AssetMetadataProjection.java:31](../../bean-index/src/main/java/com/zw3rk/bean/index/AssetMetadataProjection.java#L31)
- [Cip68.java:83](../../bean-index/src/main/java/com/zw3rk/bean/index/cnt/Cip68.java#L83)
- [OffChainTokenMetadataSource.java:22](../../bean-index/src/main/java/com/zw3rk/bean/index/cnt/OffChainTokenMetadataSource.java#L22)

Todos:

- [x] Extract the merge/provenance policy from `ScanAssetApi.metadataJson` into
  a reusable resolver/value model.
- [x] Decide the first public-projection row shape: `sentry.cnt_asset_metadata`
  is a flat merged row keyed by `(network, policy_id, asset_name)` with compact
  source tags such as `cip25+cip26` and per-field source columns. Nested
  per-source rows are not implemented.
- [x] Add tests for CIP-25+CIP-26, CIP-26 only, CIP-25 only, CIP-68+CIP-26,
  no metadata, and CIP-68 without decimals claims.
- [x] Add a specific test for the current CIP-25/CIP-68 mutual exclusion policy.

Acceptance:

- Bean API and sentry projection can reuse one documented merge policy.
- Metadata rows include enough provenance to debug source disagreements.

### PF-41 - Add CIP-25 metadata export

Status: local code/schema/tests/golden fixture complete; public sentry claim
remains blocked on staged rows, deployed Worker route evidence, and public smoke
evidence.

Depends on: PF-40.

Todos:

- [x] Export CIP-25 metadata from a from-genesis fold using
  `AssetMetadataProjection` latest-positive-mint-wins semantics.
- [x] Include slot/block/tx provenance for the mint that supplied the metadata.
- [x] Ensure snapshot-bootstrap limitations are documented if a from-genesis
  metadata fold is not available.
- [x] Add row tests for local JSONEachRow projection output.
- [x] Add a small fixture backfill/golden file.

Acceptance:

- Public sentry can claim CIP-25 metadata only after rows exist and tests prove
  source/provenance fields.

### PF-42 - Add CIP-68 current-reference metadata export

Status: local code/schema/tests/golden fixture complete for parsed common fields
and reference UTxO provenance; public sentry claim remains blocked on staged
rows, deployed Worker route evidence, and public smoke evidence.

Depends on: PF-40.

Todos:

- [x] Implement a snapshot projection that finds current reference NFT UTxOs for
  CIP-67 labelled user tokens.
- [x] Export current CIP-68 metadata with reference UTxO provenance.
- [x] Decide current raw-property exposure: local rows record
  `properties_sources`; raw source-specific JSON is not first-class in this
  slice.
- [x] Do not claim CIP-68 decimals; tests prove the resolver leaves decimals
  unknown unless another source such as CIP-26 supplies them.

Acceptance:

- Public sentry can claim CIP-68 metadata only for fields actually parsed and
  exported.

### PF-43 - Add explicit metadata table/view

Status: local table/schema/export and bounded Worker query slice complete;
public metadata claims remain blocked on staged ClickHouse rows, deployment, and
smoke evidence.

Depends on: PF-41, PF-42.

Todos:

- [x] Add ClickHouse schema for `sentry.cnt_asset_metadata`.
- [x] Add a bounded enriched view or Worker query that merges `cnt_asset` facts
  with metadata rows.
- [x] Include source fields such as `source`, `metadata_sources`,
  `name_source`, `ticker_source`, `decimals_source`, `logo_source`, and
  provenance columns.
- [x] Keep `cnt_asset` compatible for existing clients during migration.
- [x] Add schema/table-spec tests for the new projection table.
- [x] Add Worker SQL tests proving CNT metadata joins are page/key-bounded and
  DEX/live-stream routes do not scan metadata tables.

Acceptance:

- `cnt_asset.name` no longer carries ambiguous unstated provenance.
- Public routes can expose metadata without full-table scans.

### PF-50 - Update Worker CNT/DEX presentation without broad scans

Status: local metadata table-backed CNT route enrichment, provenance affordance,
and responsiveness guard slice complete.

Depends on: PF-43.

Source anchors:

- [panels.ts:264](../../cloud/sentry-api-cf/src/panels.ts#L264)
- [asset-label.ts:84](../../cloud/sentry-api-cf/src/asset-label.ts#L84)
- [chain-sql.ts:47](../../cloud/sentry-api-cf/src/chain-sql.ts#L47)

Todos:

- [x] Update `/v1/cnt/tokens` and `/v1/cnt/token` to return enriched metadata
  fields from `sentry.cnt_asset_metadata` with source/provenance.
- [x] Keep `cntTokenLabel` fallback behavior stable unless tests intentionally
  change it.
- [x] Keep DEX pair pricing as pair-asset-bounded metadata lookup or use a
  precomputed view.
- [x] Do not add heavy token metadata to ChainHub stream bundles.
- [x] Add tests for cacheable, network-scoped, bounded SQL shape.

Acceptance:

- Worker tests prove no broad `cnt_asset FINAL` or metadata full scan was added
  to DEX pair/trade routes.

### PF-51 - Add UI affordances for provenance and missing data

Status: compact API/presentation affordances complete for rows that carry source
fields, including the table-backed CNT route enrichment.

Depends on: PF-50.

Todos:

- [x] In CNT token rows, expose display name/ticker/decimals with source fields
  when the query row carries them, so missing registry/on-chain metadata is
  diagnosable.
- [x] Preserve DEX asset labels derived from raw asset ids unless a bounded
  metadata enrichment is explicitly added.
- [x] Add compact UI handling for unknown decimals/approx prices rather than
  pretending raw-unit prices are exact.

Acceptance:

- The UI can show why a token label is present or missing.
- Existing responsive DEX/CNT panel behavior does not regress.

### PF-60 - Add verification and backfill fixtures

Status: local deterministic projection fixture and JSONEachRow golden slice
complete. The shell-level guard fixture remains separate operator-script
coverage.

Depends on: PF-20, PF-30, PF-43, PF-50.

Todos:

- [x] Add a small deterministic block fixture that emits DEX rows, CNT rows,
  CIP-25 metadata, and CIP-68 metadata where possible.
- [x] Add JSONEachRow golden files for projection outputs.
- [x] Add inline Worker route fixture rows for metadata-enriched CNT responses.
- [x] Add a replay/idempotency fixture for DEX append-only rows.

Acceptance:

- A future refactor can diff expected rows without running a full chain export.

### PF-61 - Add staging/backfill runbooks

Status: local operator runbook slice complete for current DEX/CNT paths,
metadata export checks, and projection fixtures. PF-62/PF-63 evidence remains
external.

Depends on: PF-60.

Todos:

- [x] Document how to run DEX projection backfill.
- [x] Document how to run CNT snapshot export.
- [x] Document CIP-25/CIP-68 metadata export through `--token-metadata`, plus
  the staging/load checks required before public claims.
- [x] Document staging load, public swap, rollback, and post-load checks for the
  current DEX/CNT paths, with metadata promotion explicitly blocked until the
  metadata table is staged, the Worker route change is deployed, and smoke
  evidence exists.
- [x] Include exact ClickHouse checks for row counts, key coverage, metadata
  source counts, missing decimals, route cost/timeout checks, and public route
  smoke probes in
  [projection-foundation-reload-guard.md](../runbooks/projection-foundation-reload-guard.md)
  and executable form in `scripts/projection-foundation-guard.sh`.

Acceptance:

- Operator can load data without reading code.
- Public claims are tied to row-count and smoke-test evidence.

### PF-62 - Run staging proof

Status: blocked in this session: no staging/operator ClickHouse or public
deployment access was available. Do not mark complete without an archived guard
output directory.

Depends on: PF-61.

Todos:

- [ ] Run exports into a staging ClickHouse database or staged tables.
- [ ] Compare row counts and key coverage against current public tables.
- [ ] Verify no Worker route exceeds existing timeout/cost expectations.
- [ ] Verify metadata source counts are plausible before public route changes.

Acceptance:

- The implementation has staging evidence before production publication.

### PF-63 - Production release and handoff

Status: blocked in this session: no production release or post-release smoke
was run. A handoff records the next safe operator move.

Depends on: PF-62.

Todos:

- [ ] Deploy Worker changes only after ClickHouse tables/views are present.
- [ ] Run public route smoke tests for `/v1/cnt/token`, `/v1/cnt/tokens`,
  `/v1/dex/pairs`, `/v1/dex/pools`, and `/v1/dex/trades`.
- [ ] Update lode docs with accepted state and evidence.
- [x] Create/update a handoff under `lode/handoff/` for any remaining operator
  work.

Acceptance:

- The public sentry website/API reflects source-grounded metadata claims.
- Remaining work is explicitly listed, not implied done.

## 4. Subagent strategy for implementation

Use subagents only for bounded lanes with clear ownership and source anchors.
The main agent owns integration and final critical review.

- High-complexity worker: projection contracts, DEX shared step, token metadata
  source/provenance policy.
- Medium-complexity worker: Worker SQL and presentation tests, ClickHouse schema
  tests, reload-script guardrails.
- Low/medium explorer: docs/source-claim audit, generated index verification,
  row/table inventory.

Rules for all subagents:

- cite source file:line anchors for every finding;
- do not revert edits made by other agents;
- do not claim public capability until row/schema/test evidence exists;
- keep write scopes disjoint when editing in parallel;
- return changed files and verification run.

## 5. Verification gates

Minimum local gates per phase:

- Documentation only: `bash scripts/lode-index.sh`, then
  `bash scripts/lode-index.sh --check`, then `make docs-check NIX=`.
- Java projection changes: focused `:bean-index:test` tests first, then
  `make index-test NIX=` or the nix equivalent if available.
- Worker changes: `make sentry-api-cf-test NIX=`.
- Script/runbook changes: `make shellcheck-check NIX=` when shell scripts
  change.
- Production-affecting changes: staging ClickHouse load and public route smoke
  evidence before accepted-state docs are updated.

## 6. Done definition

This plan is done when:

- source claims for current CNT/DEX metadata are corrected;
- projection contracts exist and are used by DEX/CNT export paths;
- token metadata has explicit provenance rows or fields;
- Worker routes expose enriched metadata through bounded queries;
- regression tests pin row contracts and SQL shape;
- operator runbooks describe staging, release, rollback, and smoke checks;
- lode handoff records accepted state and any remaining gaps.
