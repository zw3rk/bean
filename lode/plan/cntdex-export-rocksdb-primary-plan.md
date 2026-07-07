---
type: Plan
title: "cntDexExport RocksDB-primary — phased implementation plan"
---

# cntDexExport RocksDB-primary — implementation plan

- **Date:** 2026-07-07
- **Decision / PRD:** [ADR-0039](../decisions/0039-rocksdb-primary-index-backend.md) ·
  [cntdex-export-rocksdb-primary-prd.md](cntdex-export-rocksdb-primary-prd.md)
- **Module:** `bean-index` (all paths below are under `bean-index/src/main/java/com/zw3rk/bean/index/`).
- **Rule 0/4/8:** every phase is test-first — a failing test that demands the behaviour precedes the code.

## Guiding constraints (from the source)

- The read view **must not** be a `RocksDbIndex` — that constructor rebuilds projections and assumes a
  writable primary (`RocksDbIndex.java:214-288,1476-1503`). Build a distinct read-only view.
- Pin to the writer's Cf enum + `SCHEMA_VERSION` (`RocksDbIndex.java:95,124-147`); reuse the exact CF
  descriptor construction (`:247-262`) so the secondary/read-only open matches byte-for-byte.
- Cap block cache small and `fillCache(false)` on scans (`:1135,1189,1269,1643-1651`).
- Read `ASSET_HOLDER_COUNT` directly; never route CNT holder counts through
  `AssetAnalytics.stats`→`matchesByAsset` (`AssetAnalytics.java:63`).

## Phase 0 — Extract a shared read-open core (refactor under green)

**Goal:** reuse `RocksDbIndex`'s CF-descriptor + options construction without duplicating it.

- Extract the `DBOptions`/`ColumnFamilyOptions`/`BlockBasedTableConfig`/descriptor-list construction
  (`RocksDbIndex.java:224-262`) into a small package-private helper (`RocksDbSchema`) returning the
  ordered `List<ColumnFamilyDescriptor>` and the tuning options, so both the writer and the new read
  view build identical CFs.
- **Tests:** existing `RocksDbIndexTest` must stay green (pure refactor); add
  `RocksDbSchemaTest.descriptorsMatchCfEnumOrder`.

## Phase 1 — `RocksDbReadView` (read-only `QueryIndex` over secondary / read-only)

**New file:** `RocksDbReadView.java` — a read-only `QueryIndex` (implements `QueryIndex` and
`AssetAnalytics.LeaderboardSource`) that opens the store without the writer path.

- **Open modes** (one class, a `Mode` param):
  - `SECONDARY` → `RocksDB.openAsSecondary(dbOptions, primaryPath, secondaryPath, descriptors, handles)`
    + a `catchUp()` calling `tryCatchUpWithPrimary()`.
  - `READ_ONLY` → `RocksDB.openReadOnly(dbOptions, primaryPath, descriptors, handles)`.
  - `CHECKPOINT` is just a `READ_ONLY`/normal open of an independent checkpoint dir — no special mode.
- **Query surface:** implement the `QueryIndex` reads the export uses by **reading CFs directly**,
  mirroring `RocksDbIndex`'s query bodies (`getMatch` `:934`, `matchesByAsset` `:966`, `datum` `:986`,
  `assetSupply` `:1104`, `assetFirstMintSlot` `:1114`, `mintedAssets` `:1132`, `tx` `:1094`). Reuse the
  same codecs (`IndexCodecs`, `MatchCodec`) — the byte contract is shared.
- **New public read the export needs:** `long assetHolderCount(AssetId)` (promote the private
  `RocksDbIndex.java:1123-1130` read into the view) and a streaming
  `forEachPositiveAsset(BiConsumer<AssetId, AssetSeed>)` that co-scans `ASSET_SUPPLY` (value = supply,
  skip `signum≤0`) joined with `ASSET_FIRST_MINT` + `ASSET_HOLDER_COUNT` in one pass.
- **MultiGet helper:** `List<byte[]> multiGet(Cf, List<byte[]> keys)` over `db.multiGetAsList(...)` for
  the DEX per-block batched lookups and any list-driven scalar gets.
- **Projection-readiness guard:** on open, check the holder-projection state marker
  (`META_HOLDER_PROJECTION_STATE`, `RocksDbIndex.java:449-464`); if not `current`, refuse the RocksDB CNT
  path and signal fallback (the store was built without `finishSettledBackfill`).
- **Tests (`RocksDbReadViewTest`):**
  - positive: a store written by `RocksDbIndex`, reopened via `READ_ONLY`, returns identical
    `assetSupply` / `assetFirstMintSlot` / `assetHolderCount` / `matchesByAsset` / `mintedAssets`.
  - positive: `SECONDARY` opened alongside a still-open writer coexists (no lock error), and
    `catchUp()` after new writer `apply`s makes the new rows visible.
  - negative: opening a store with a stale holder-projection marker reports not-ready.
  - negative: a Cf/schema-version drift fails the open loudly.

## Phase 2 — RocksDB-sourced CNT emit (no sort-merge)

**Edit:** `CntDexExportMain.java` — add a RocksDB CNT path parallel to `writeCntRowsFromOffHeap`
(`:552-600`).

- New `writeCntRowsFromRocksDb(network, RocksDbReadView view, cip26, sink)`:
  co-scan `view.forEachPositiveAsset(...)` and for each asset emit
  `CntAssetRows.row(network, asset, supply, holderCount, firstMintSlot, cip26)` — the **scalar** overload
  (`CntAssetRows.java:47`), reading the precomputed `ASSET_HOLDER_COUNT`. **No `holderCounts()`
  sort-merge, no temp `LsmSortedStore`.**
- Leave `writeCntRowsFromOffHeap` + `holderCounts` (`:552-668`) intact as the fallback.
- **Tests:** `CntDexExportMainTest` — the RocksDB CNT emit over a fixture store equals the expected rows;
  and it performs **zero** `matchesByAsset` calls (assert via a counting `QueryIndex` wrapper) — proving
  it reads the projection, not the rescan.

## Phase 3 — Source selection: RocksDB default, LSM explicit fallback

**Edit:** `CntDexExportMain.main` source-selection (`:82-198`).

- New flags: `--rocksdb-index=<primary current dir>` (+ optional `--rocksdb-secondary-dir=<scratch>`
  defaulting to a temp dir, `--rocksdb-read-mode=secondary|readonly|checkpoint`,
  `--rocksdb-checkpoint=<dir>`).
- **Selection precedence:** `--rocksdb-index` (primary) > `--off-heap-index` (fallback) > in-memory
  replay. If neither index flag is given for a CNT run, error with guidance (mirrors the existing
  `--cnt-only requires --off-heap-index`, `:188-190`).
- DEX context index: when `--rocksdb-index` is set, pass the `RocksDbReadView` as the `contextIndex`
  (`QueryIndex`) into `DexCntEnricher` (`:167-172`) instead of `OffHeapIndex`. WINGRIDERS_V2 /
  SundaeSwap-V3 keep requiring *a* context index but accept the RocksDB view.
- **Tests:** `CntDexExportMainTest` — flag parsing/precedence; `--rocksdb-index` selects the RocksDB
  path; `--off-heap-index` still selects the LSM path; both-absent errors.

## Phase 4 — Byte-identical gate

- **Synthetic IT (primary gate):** `RocksDbVsLsmCntExportIT` — build a small synthetic ImmutableDB with
  hand-computable holder counts, fold into both `RocksDbIndex` and `OffHeapIndex`, run both CNT emits to
  in-memory sinks, assert identical sorted rows (all stable fields). Include burn-to-zero, re-mint,
  multi-address holders, spent-output exclusion.
- **Frozen-tip diff harness (production confirmation, opt-in):** a script
  `scripts/cntdex-rocksdb-vs-lsm-diff.sh` that takes a `Checkpoint.createCheckpoint` of the live store at
  the LSM's build tip, runs both emits to `--out-dir`s, sorts by `(policy_id, asset_name)`, and diffs the
  stable fields; asserts zero diffs. Documented, not in CI (needs the real stores).
- Wire the checkpoint trigger: a tiny in-node admin entrypoint (or a `BeanIndexMain --rocksdb-checkpoint`
  subcommand run against a *quiesced* unit) since `Checkpoint.create(db)` needs the live handle.

## Phase 5 — Operationalize + fallback wiring

- Update `scripts/cip26-cnt-reload.sh` (default `--off-heap-index=/srv/bean-index/fg/<net>-lsm-idx`,
  `:17,114`) to default to `--rocksdb-index=/srv/bean-index/rocksdb/<net>/current
  --rocksdb-read-mode=secondary`, with `--off-heap-index` as the documented fallback env override.
- Update `scripts/sundae-v3-backfill-load.sh` context-index wiring similarly (keep LSM fallback until
  DEX context is re-validated on RocksDB).
- Cap the export's block cache (`BEAN_INDEX_ROCKSDB_BLOCK_CACHE_MB=256`) in the reload scripts so the
  secondary does not pressure the node on the 62 GB box.
- **USAGE.md:** record the new invocation (`--rocksdb-index`, read-mode flags, the diff harness).

## Phase 6 — Retire the LSM from the export default (gated)

- Only after Phase 4 passes **and** DEX context resolution is proven on RocksDB: make `--rocksdb-index`
  mandatory-by-default for the reload scripts and stop building the 487 GB `<net>-lsm-idx` **for the
  export**. Reclaim the disk after a soak.
- Keep the LSM engine (ADR-0030) and the `--off-heap-index` fallback + oracle path documented and
  test-covered. Do **not** remove `holderCounts`/the sort-merge — it is the fallback and the oracle.

## Files touched (summary)

| File | Change |
|---|---|
| `RocksDbSchema.java` (new) | Shared CF-descriptor + options construction (Phase 0) |
| `RocksDbReadView.java` (new) | Read-only `QueryIndex` over secondary/read-only; `assetHolderCount`, `forEachPositiveAsset`, `multiGet`, `catchUp` (Phase 1) |
| `CntDexExportMain.java` | RocksDB CNT emit + source selection + DEX context (Phases 2-3) |
| `RocksDbReadViewTest`, `CntDexExportMainTest`, `RocksDbVsLsmCntExportIT` (new/edit) | Test gates (Phases 1,2,4) |
| `scripts/cip26-cnt-reload.sh`, `scripts/sundae-v3-backfill-load.sh`, `scripts/cntdex-rocksdb-vs-lsm-diff.sh` (new) | Ops wiring + diff harness (Phases 4-5) |
| `USAGE.md` | Invocation reference (Phase 5) |

## Risks / open questions

- **Secondary block-cache memory on the 62 GB box.** Mitigated by the 256 MB cap + `fillCache(false)`;
  the CNT emit only touches three small projection CFs.
- **`tryCatchUpWithPrimary` cadence vs a compacting primary.** Secondary handles primary file deletion
  by design (re-reads MANIFEST); read-only does not — another reason secondary is the default.
- **Checkpoint trigger needs an in-node hook.** Scope the smallest admin entrypoint; only needed for the
  frozen-tip oracle diff and migrations, not the steady-state export.
- **DEX context parity on RocksDB.** WINGRIDERS_V2 datum-hash pool resolution must be re-validated on the
  RocksDB view before the LSM fallback is dropped (Phase 6 gate).
