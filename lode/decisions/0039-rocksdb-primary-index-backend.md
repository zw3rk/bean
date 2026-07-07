---
type: ADR
title: "ADR-0039: RocksDB is the primary index backend everywhere feasible; the LSM is the fallback"
---

# ADR-0039: RocksDB is the primary index backend everywhere feasible; the LSM is the fallback

- **Status:** Proposed
- **Date:** 2026-07-07
- **Related:** [ADR-0030](0030-analytics-index-lsm.md) (the analytics-index LSM — `OffHeapIndex` /
  `LsmSortedStore`, the from-genesis build structure this makes the *fallback* for the export),
  [ADR-0037](0037-bean-index-zero-downtime-restart.md) (the RocksDB single-writer lock — the coexistence
  blocker this ADR must clear), [ADR-0011](0011-bean-index-component.md) (bean-index component),
  [ADR-0033](0033-cardanoscan-compat-surface.md) (the read surface RocksDB already serves).
- **Companion docs:** [cntdex-export-rocksdb-primary-prd.md](../plan/cntdex-export-rocksdb-primary-prd.md)
  (problem + read-mode analysis + query mapping), [cntdex-export-rocksdb-primary-plan.md](../plan/cntdex-export-rocksdb-primary-plan.md)
  (phased implementation).

> **ADR-number note.** This worktree's `lode/decisions/` currently maxes at 0035, but `master` already
> holds 0036–0038. This ADR is numbered **0039** to clear `master`'s 0038 so it survives the rebase onto
> `master` without collision. If the main agent reconciles differently, renumber before merge.

## Context

`bean-index` has three interchangeable backends selected by `--backend`
(`BeanIndexMain.backendFactory`, `bean-index/.../BeanIndexMain.java:394-399`): `snapshot`, `lsm`
(`OffHeapIndex` over `LsmSortedStore`, ADR-0030), and `rocksdb` (`RocksDbIndex`). The **live serving
nodes on `idx` run `--backend=rocksdb` folded from genesis** — the persistent store at
`/srv/bean-index/rocksdb/<net>/current` (46 GB Snappy-compressed on mainnet) carries every column
family: `matches`, `spentAt`, `byAsset`, `byPolicy`, `byAddress`, `txById`, `assetSupply`,
`assetFirstMint`, `assetHolderCount`, and more (`RocksDbIndex.java:124-152`). At **schema v6** the
inventory added `assetMetadata` (`Cf.ASSET_CIP25`) — the per-asset latest positive-mint CIP-25
(label-721) metadata, maintained incrementally on `apply`/`applySettled` so the CNT+metadata export
reads it fold-free instead of re-folding the ImmutableDB
([cip25-metadata-cf-foldfree-export-prd.md](../plan/cip25-metadata-cf-foldfree-export-prd.md), #96).

The offline analytics **export** (`CntDexExportMain`) does **not** use that store. Its CNT path opens a
*separate* LSM — `OffHeapIndex.openExisting(--off-heap-index)`, defaulting to
`/srv/bean-index/fg/<net>-lsm-idx` (487 GB, `scripts/cip26-cnt-reload.sh:17,114`) — and random-reads it
for CIP-68 resolution and holder counting (`CntDexExportMain.java:552-668`). The holder count is
recomputed on every run by a **sort-merge** of the `matches` + `spentAt` iterators into a temporary
`LsmSortedStore` (`CntDexExportMain.java:615-668`). That sort-merge was just made fast, but it is still a
full pass over the 487 GB store, and it keeps a **second, 487 GB, offline-only copy of the whole history
alive purely to serve the export** — on top of the 46 GB store the node already maintains.

Two facts make the LSM the wrong *primary* source for the export:

1. **RocksDB already precomputes what the export recomputes.** The holder count the sort-merge derives is
   a **maintained projection** on the RocksDB store: `Cf.ASSET_HOLDER_COUNT` (per-asset distinct-holder
   tally) and `Cf.ASSET_ADDRESS_QTY`, updated incrementally by `apply` (`RocksDbIndex.java:531-539`) and
   rebuilt at `finishSettledBackfill` → `initializeHolderProjection` → `rebuildHolderProjection`
   (`RocksDbIndex.java:577-584,1476-1503`). `assetHolderCount(asset)` is a single point get
   (`RocksDbIndex.java:1123-1130`). So the export's most expensive step does not need to run at all
   against RocksDB.
2. **RocksDB is 46 GB compressed + block-cached; the LSM is 487 GB uncompressed random.** The dominant
   asset-scalar reads (`assetSupply`, `assetFirstMint`, `assetHolderCount`) are one small record per
   asset, held in three small, sequentially-scannable CFs — never touching the 46 GB `matches`/`byAsset`
   data.

**The blocker.** The serving node holds RocksDB's **exclusive single-writer lock** on the `current` dir
(ADR-0037 §Forces: "`RocksDB.open` is exclusive; two instances cannot open the same `current` dir"). A
coexisting export cannot `RocksDB.open()` it. This ADR must pick a coexistence read-mode.

The pinned `org.rocksdb:rocksdbjni:10.10.1` (`bean-index/build.gradle.kts:26`) exposes — verified in the
jar's class constant pools — `openReadOnly`, `openAsSecondary` (+ `secondaryPath`),
`tryCatchUpWithPrimary`, `multiGetAsList`, `multiGetByteBuffers`, `getUpdatesSince`, and
`org.rocksdb.Checkpoint.createCheckpoint`. All four coexistence options are therefore available.

## Decision

**Make RocksDB the primary source for the offline analytics export (and any offline read path), with the
LSM demoted to an explicit, documented fallback.** Concretely:

1. **Coexistence read-mode: RocksDB *secondary* (`openAsSecondary` + `tryCatchUpWithPrimary`)** is the
   primary mechanism. It is the mode RocksDB designed for a read-only follower tailing a live primary:
   it does **not** contend for the primary's write lock, adds **near-zero disk** (it shares the
   primary's SST files read-only and writes only a small `secondaryPath` info-log dir), and refreshes
   on demand via `tryCatchUpWithPrimary()` (replays the primary's MANIFEST + WAL). This is the only
   option compatible with the 62 GB / disk-pressured box that already rejected a full-store copy
   (ADR-0037 alt (a)), and unlike a checkpoint it needs **no cooperation from the node process**.
2. **Read-only (`openReadOnly`) is the simpler one-shot fallback** for an export run where a static
   point-in-time snapshot is acceptable and the operator accepts the compaction-race caveat (below).
3. **Checkpoint (`Checkpoint.createCheckpoint`) is reserved for an isolated, stable snapshot** — the
   byte-identical oracle diff (both stores frozen at one tip) and schema migrations. It requires an
   in-node trigger (it is created from the live `RocksDB` handle) so it is not the default export path.
4. **A separate periodically-synced copy (rsync) is rejected** as the default: it doubles disk (46 →
   92 GB) and is stale by the copy interval — the same cost that killed blue-green in ADR-0037.
5. **The export reads the maintained projections directly, never via `matchesByAsset`.** A read-only
   RocksDB view exposes `assetHolderCount` / a positive-supply co-scan so the CNT emit reads
   `ASSET_HOLDER_COUNT` instead of re-deriving holders through
   `AssetAnalytics.stats` → `holderCount` → `matchesByAsset` (`AssetAnalytics.java:63,77`), which would
   be an O(refs) random scan per asset on *any* backend.
6. **`CntDexExportMain` defaults to RocksDB; `--off-heap-index` (LSM) becomes the explicit fallback.**
7. **Byte-identical is a gate, not an aspiration.** The RocksDB-sourced export must emit the same
   `cnt_asset` rows as the LSM path (both fold the same from-genesis ImmutableDB). The sort-merge LSM
   path is the correctness **oracle**; a synthetic-ground-truth IT is the primary gate and a
   full-store frozen-tip diff is the production confirmation.

## Consequences

Positive:

- The export's expensive holder-count **sort-merge disappears** on the primary path — the CNT emit
  collapses to a co-scan of three small projection CFs (`ASSET_SUPPLY`, `ASSET_FIRST_MINT`,
  `ASSET_HOLDER_COUNT`), reading precomputed values, with optional `multiGetAsList` batching for the
  residual per-asset scalar gets and the DEX per-block context lookups.
- One store instead of two: once the RocksDB path is proven byte-identical, the **487 GB LSM can be
  retired from the export's default**, reclaiming that disk. The LSM engine (ADR-0030) stays as the
  from-genesis *build* structure and as the export's documented fallback/oracle.
- No new native dependency (RocksDB is already the serving backend), no schema change, and secondary
  mode adds no memory beyond a small, capped block cache
  (`bean.index.rocksdb.blockCacheMb`, `RocksDbIndex.java:1643-1651`).

Negative / follow-ups:

- **Secondary freshness is flush-bounded.** A secondary sees the primary's data only up to its last
  *flushed* WAL/manifest at catch-up; unflushed memtable rows are invisible until flushed. For a
  **settled** export (it folds settled history well behind the live tip) this is correct — but it must
  be documented so no one mistakes a secondary export for tip-current.
- **Read-only carries a compaction-race caveat.** A `openReadOnly` instance can reference an SST the
  primary deletes mid-compaction; it is a static snapshot that must be reopened to refresh. Acceptable
  for a short batch export, riskier than secondary under active compaction — hence secondary is primary.
- **A read-only view is not a `LiveIndex`.** `RocksDbIndex`'s constructor maintains projections
  (`initializeMetadata` → `rebuildHolderProjection`, `RocksDbIndex.java:214-288`) and assumes a
  writable primary; it must not run against a secondary/read-only handle. The export needs a distinct
  read-only `QueryIndex` view (a new `RocksDbReadView`) rather than reusing `RocksDbIndex`.
- **CF-schema pinning.** `openAsSecondary` must pass the full 24-CF descriptor list at the same
  `SCHEMA_VERSION` (`RocksDbIndex.java:95,258-262`); a drift fails the open. The read view pins to the
  writer's Cf enum.

## Alternatives considered

- **(a) RocksDB read-only (`openReadOnly`).** Coexists with the primary and is the simplest to wire, but
  it is a point-in-time snapshot with no tailing and a compaction-file-deletion race. Kept as the
  one-shot fallback, not the default (decision point 2).
- **(c) Checkpoint (`Checkpoint.createCheckpoint`).** A cheap hard-linked, fully-isolated, independently
  openable snapshot — ideal for the frozen-tip oracle diff and migrations, but it must be created from
  the live node handle (needs an in-node trigger) and its disk diverges from the primary as compaction
  breaks the hard links. Reserved for isolated snapshots (decision point 3).
- **(d) Periodic rsync copy.** Operationally trivial but doubles disk and is interval-stale; rejected as
  default on the same box-capacity grounds as ADR-0037's blue-green rejection (decision point 4).
- **Keep the LSM as the export primary (status quo + sort-merge).** Now fast, but keeps a 487 GB
  offline-only second copy alive and recomputes a projection RocksDB already maintains. Rejected as the
  primary; retained as the fallback/oracle.
- **Retire the LSM entirely now.** Rejected until the RocksDB path is proven byte-identical and the
  WINGRIDERS_V2 / SundaeSwap-V3 context resolution (which today *requires* `--off-heap-index`,
  `CntDexExportMain.java:89-94`) is re-validated on RocksDB. The LSM is also the correctness oracle;
  removing the oracle before the replacement is proven is premature.
