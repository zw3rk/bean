---
type: PRD
title: "cntDexExport on RocksDB-primary — coexistence read-mode, projection reads, byte-identical fallback"
---

# cntDexExport on RocksDB-primary — PRD

- **Date:** 2026-07-07
- **Decision:** [ADR-0039](../decisions/0039-rocksdb-primary-index-backend.md)
- **Implementation plan:** [cntdex-export-rocksdb-primary-plan.md](cntdex-export-rocksdb-primary-plan.md)
- **Related:** [ADR-0030](../decisions/0030-analytics-index-lsm.md) (LSM),
  [ADR-0037](../decisions/0037-bean-index-zero-downtime-restart.md) (the RocksDB lock).

## 1. Problem

The offline analytics export (`CntDexExportMain`) is the tool that materializes `sentry.cnt_asset` and
the DEX rows into the Kalxas ClickHouse cache. It sources from a **487 GB offline-only LSM**
(`/srv/bean-index/fg/<net>-lsm-idx`, `scripts/cip26-cnt-reload.sh:114`) via
`OffHeapIndex.openExisting` (`CntDexExportMain.java:559`), and recomputes CIP-68 holder counts with a
full sort-merge of the `matches` + `spentAt` iterators (`CntDexExportMain.java:615-668`). Meanwhile the
**live serving node** maintains a 46 GB Snappy-compressed RocksDB store at
`/srv/bean-index/rocksdb/<net>/current` that already precomputes those holder counts as projections.

We want RocksDB as the **primary** export source (one store, compressed, projections precomputed), with
the LSM kept only as a fallback/oracle. Three things stand in the way and this PRD resolves them: the
**exclusive-lock blocker**, the **query mapping** (does RocksDB expose what the emit needs), and the
**byte-identical guarantee**.

## 2. The lock blocker and the chosen read-mode

The serving node holds RocksDB's exclusive single-writer lock on `current` (ADR-0037 §Forces). A
coexisting export cannot `RocksDB.open()` it. The pinned `rocksdbjni:10.10.1`
(`bean-index/build.gradle.kts:26`) supports four coexistence options — all verified present in the jar
(`openReadOnly`, `openAsSecondary`+`secondaryPath`, `tryCatchUpWithPrimary`, `Checkpoint.createCheckpoint`,
`multiGetAsList`, `getUpdatesSince`).

| Option | Coexists with live writer? | Freshness | Extra disk | Extra memory | Needs node cooperation? |
|---|---|---|---|---|---|
| **(b) Secondary** `openAsSecondary` + `tryCatchUpWithPrimary` | **Yes, by design** (no lock contention) | on-demand catch-up (replays MANIFEST+WAL); **flush-bounded** | ~0 (shares primary SSTs; own small `secondaryPath` log dir) | own block cache (cap small) | **No** |
| (a) Read-only `openReadOnly` | Yes (no lock) | static snapshot at open; reopen to refresh; **compaction-file-deletion race** | ~0 | own block cache | No |
| (c) Checkpoint `Checkpoint.createCheckpoint` | Snapshot is independent (own lock) | frozen at creation time | hard-links (cheap), diverges as primary compacts | own block cache | **Yes** — created from the live `RocksDB` handle |
| (d) Periodic rsync copy | Independent copy | interval-stale | **2× (46→92 GB)** | own block cache | No (but needs a sync job) |

**Chosen: (b) Secondary as primary; (a) read-only as the one-shot fallback; (c) checkpoint reserved for
the frozen-tip oracle diff and migrations; (d) rejected.** Rationale in ADR-0039 §Decision. The decisive
factors: secondary is purpose-built for a read follower of a live writer, contends for no lock, costs
near-zero disk on the capacity-constrained box, and needs no in-node hook.

**Secondary semantics to honor in the design:**

- **Flush-bounded freshness.** A secondary sees data only up to the primary's last flushed WAL/manifest
  at `tryCatchUpWithPrimary()`. The export folds **settled** history (tip well behind the live window),
  and the writer flushes on a 128 MB write buffer and on close (`RocksDbIndex.java:252-253,1821-1828`),
  so the export lags live tip by at most about one flush — acceptable for a settled analytics cache.
  This must be advertised, never silently assumed tip-current.
- **CF-schema pinning.** `openAsSecondary` passes the full 24-CF descriptor list at the writer's
  `SCHEMA_VERSION` (`RocksDbIndex.java:95,124-147,258-262`). The read view pins to the same Cf enum;
  a drift fails the open loudly.
- **Memory cap.** The secondary opens its own block cache; on the 62 GB box (node ~50 GB) cap it small
  (256–512 MB) via `bean.index.rocksdb.blockCacheMb` (`RocksDbIndex.java:1643-1651`) and set
  `fillCache(false)` on scan iterators (existing precedent, `RocksDbIndex.java:1135,1189,1269`).
- **Not a `LiveIndex`.** A read-only/secondary handle must not run `RocksDbIndex`'s projection-rebuilding
  constructor. The export needs a new read-only `QueryIndex` view (`RocksDbReadView`), not a reused
  `RocksDbIndex`.

## 3. RocksDbIndex query mapping — what the emit needs vs what exists

`RocksDbIndex implements LiveIndex` and `LiveIndex extends QueryIndex` (`RocksDbIndex.java:88`,
`LiveIndex.java:27`), so a RocksDB read view is a drop-in `QueryIndex` for `DexCntEnricher` and the
generic CNT path. Every `OffHeapIndex` method the export uses maps to a RocksDB CF read:

| Export need (LSM today) | LSM source | RocksDB equivalent | CF / cost |
|---|---|---|---|
| positive-supply assets + supply | `forEachAssetSupply` (`CntDexExportMain.java:602-613`, `OffHeapIndex.java:621`) | scan `ASSET_SUPPLY`, keep `signum>0` (same pattern as `buildTopSupplyLeaderboard`, `RocksDbIndex.java:1266-1289`) | `ASSET_SUPPLY`, one small record/asset, sequential |
| first-mint slot | `assetFirstMintSlot` (`OffHeapIndex.java:491`) | `assetFirstMintSlot` (`RocksDbIndex.java:1113-1121`) | `ASSET_FIRST_MINT` point get / MultiGet |
| **holder count** | **sort-merge** `matchEntries`+`spentEntries` → temp LSM → count (`CntDexExportMain.java:615-668`) | **`assetHolderCount`** precomputed projection (`RocksDbIndex.java:1123-1130`) | `ASSET_HOLDER_COUNT` point get / MultiGet — **no sort-merge** |
| all minted assets | `mintedAssets` (`OffHeapIndex.java:567`) | `mintedAssets` (`RocksDbIndex.java:1132-1145`) | `ASSET_SUPPLY` scan (may include supply≤0; filter) |
| DEX context: pool datum / asset lookup | `matchesByAsset`, `getMatch`, `datum` on OffHeap | `matchesByAsset` (`:966`), `getMatch` (`:934`), `datum` (`:986`) | `BY_ASSET` prefix scan + `MATCHES`/`SPENT_AT`; point gets |

**The crux:** the holder count the export sort-merges is a **maintained projection** on RocksDB
(`ASSET_HOLDER_COUNT`, updated incrementally by `apply` at `RocksDbIndex.java:531-539` and rebuilt at
`finishSettledBackfill`→`rebuildHolderProjection`, `:577-584,1476-1503`). So the CNT emit reads it
instead of recomputing it.

**A gap to fix:** the generic CNT path `writeCntRows(QueryIndex, …)` (`CntDexExportMain.java:739-749`)
routes holder counts through `CntAssetRows.row(network, QueryIndex, asset, cip26)` →
`AssetAnalytics.stats` → `holderCount`, which **iterates `matchesByAsset(asset)` per asset**
(`AssetAnalytics.java:63,77`). On RocksDB that is a `BY_ASSET` prefix scan + per-ref `MATCHES`/`SPENT_AT`
gets for **every** positive asset — random and catastrophic at mainnet scale. So the RocksDB path must
**not** reuse `writeCntRows`/`AssetAnalytics.stats` for holder counts; it must read `ASSET_HOLDER_COUNT`
directly. This requires exposing `assetHolderCount` (currently private) via the read view — or a batched
positive-asset emit (below). `RocksDbIndex` already implements `AssetAnalytics.LeaderboardSource`
(`RocksDbIndex.java:89`), the same "read the projection, don't rescan" fast-path pattern
(`AssetAnalytics.java:111,126`); we extend that pattern to the CNT emit.

## 4. MultiGet analysis — is the emit fast without the sort-merge?

**Question:** does RocksDB + `multiGetAsList` make the emit fast without the sort-merge — is 46 GB
compressed + block cache + MultiGet inherently fast where 487 GB random was not?

**Answer: YES for the CNT emit — and the decisive reason is the precomputed projection, not MultiGet.**

- The LSM's slow step is `holderCounts()` — a full sort-merge over `matches` (350 M mainnet records) +
  `spentAt` into a temp `LsmSortedStore`, then a count pass (`CntDexExportMain.java:615-668`). That is the
  487 GB, disk-bound work.
- On RocksDB there is **no holder recomputation at all**: the count is read from `ASSET_HOLDER_COUNT`.
  The CNT emit collapses to a **co-scan of three small projection CFs** (`ASSET_SUPPLY`,
  `ASSET_FIRST_MINT`, `ASSET_HOLDER_COUNT`) — one tiny record per asset, a few GB total, **sequential**,
  never touching the 46 GB `matches`/`byAsset`/`byAddress` data. Fast because the answer is precomputed.
- **MultiGet is a secondary optimization**, not the reason CNT is fast. If the emit is driven from a list
  of assets (rather than a co-scan), `multiGetAsList(handles, keys)` coalesces the per-asset
  `ASSET_FIRST_MINT`/`ASSET_HOLDER_COUNT` point gets into one JNI batch with internal locality sorting —
  strictly better than N `db.get` calls (the store today only does single-key `db.get`,
  `RocksDbIndex.java:1566-1569`; no MultiGet is used yet).
- **MultiGet's clearest win is the DEX context path** — the per-block `getMatch` / `matchesByAsset` /
  `datum` lookups for WINGRIDERS_V2 datum-hash pools and SundaeSwap-V3 context trades
  (`CntDexExportMain.java:89-94,152-186`). Coalescing a block's lookups into one batch over the 46 GB
  compressed store with the 1 GB block cache + bloom filters beats the LSM's per-lookup binary search
  across runs on the 487 GB store. This is where "46 GB compressed + block cache + MultiGet is inherently
  faster than 487 GB random" is literally true.

**Net:** sort-merge is **not needed** on the RocksDB path. It remains only in the LSM fallback.

## 5. Byte-identical cross-check (the LSM is the oracle)

Both backends fold the **same** from-genesis ImmutableDB, so at the same tip they must emit identical
`cnt_asset` rows. Design:

1. **Synthetic ground-truth IT (primary gate, CI-able, no 487 GB store).** Build a small synthetic
   ImmutableDB whose per-asset supply / first-mint / distinct-holder counts are **hand-computable**. Fold
   it into both a `RocksDbIndex` and an `OffHeapIndex`; run the RocksDB-primary emit and the LSM emit;
   assert identical rows. Deterministic, isolates the unit, injects the exact edge cases (burn-to-zero,
   re-mint, multi-address holders, spent-output exclusion). This follows the project's
   "synthetic ground truth over an external oracle" rule.
2. **Full-store frozen-tip diff (production confirmation).** Freeze **both** stores at one tip T — use a
   RocksDB **checkpoint** (`Checkpoint.createCheckpoint`) taken at the LSM's build tip so both are stable
   and independently openable — run each emit to a `--out-dir`, sort both JSONEachRow outputs by
   `(policy_id, asset_name)`, and diff. Assert **zero** differences on the stable fields
   (`network`, `policy_id`, `asset_name`, `fingerprint`, `supply`, `holder_count`, `first_mint_slot`).
   The CIP-26 fields (`ticker`, `decimals`, `name`) come from the same registry files
   (`CntAssetRows.java:47-71`) so are identical by construction.
3. **Tip alignment is mandatory.** A secondary caught-up to live tip vs an LSM built to an older T will
   legitimately differ by the catch-up delta — that is *not* a bug. The diff must pin both to the same T
   (checkpoint at the LSM tip), or restrict the comparison to assets settled at `≤ T_min`.

## 6. Fallback semantics and whether the LSM can be retired

- **Default flips to RocksDB.** `CntDexExportMain` opens the RocksDB read view by default;
  `--off-heap-index` (LSM) becomes the **explicit fallback** and the oracle. Selection is documented in
  the plan (§CLI).
- **When the fallback is still needed:** (i) as the byte-identical oracle; (ii) WINGRIDERS_V2 /
  SundaeSwap-V3 context resolution currently *requires* `--off-heap-index` (`CntDexExportMain.java:89-94`)
  and must be re-validated on RocksDB before that requirement is dropped; (iii) a RocksDB store built
  without `finishSettledBackfill` would have an empty holder projection — the export must detect this
  (projection-state marker, `RocksDbIndex.java:449-464`) and fall back.
- **Retirement of the 487 GB LSM (disk savings):** possible **for the export** once (i) the synthetic IT
  and the frozen-tip diff both pass and (ii) DEX context resolution is proven on RocksDB. Reclaim the
  487 GB only after a soak. The **LSM engine itself is not retired** — it remains the ADR-0030
  from-genesis *build* structure and the documented export fallback. Sort-merge stays in the fallback
  only.

## 7. Non-goals

- Changing the serving node's backend or the RocksDB schema (read-only consumer only).
- Making the export tip-current (it is a settled export; freshness is flush-bounded and advertised).
- Retiring the LSM build path or the `lsm` serving backend (ADR-0030 stands).
