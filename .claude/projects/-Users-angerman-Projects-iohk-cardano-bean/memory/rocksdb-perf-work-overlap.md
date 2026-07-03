---
name: rocksdb-perf-work-overlap
description: where the teammate's RocksDB perf-tuning lives and what it owns (avoid conflict)
metadata:
  type: project
---

A teammate does RocksDB perf-tuning in `~/Projects/iohk/cardano-bean-rocksdb-profile-work` — a **plain directory copy (NOT a git repo, ~217MB), all work uncommitted**, snapshotted ~around canonical commit `f706fbfd2` with its own drift. Their active edits (mtime Jun 30) are all in the `bean-index` module:

- **`RocksDbIndex.java` grew 769→1518 lines.** Three thrusts: (1) RocksDB options tuning (1 GiB LRU block cache via `--rocksdb-block-cache-mb`, BloomFilter 10b/key, `BlockBasedTableConfig`, parallelism/write-buffer tuning, `BoundedReadOptions` upper-bound prefix scans); (2) **rich-token leaderboard fast-path** — `implements AssetAnalytics.LeaderboardSource`, bounded top-N `PriorityQueue` over CFs `ASSET_SUPPLY`/`ASSET_FIRST_MINT`/`ASSET_HOLDER_COUNT` + per-ranking `LeaderboardCache` warmed at open; (3) **holder projection persistence** — CFs `ASSET_ADDRESS_QTY`+`ASSET_HOLDER_COUNT`, `rebuildHolderProjection()` on version mismatch at open.

**DO NOT edit their leaderboard / RocksDbIndex code** — they own it and are actively editing. Our leaderboard root-cause (the `A·log A` per-key `db.get` amplification in `AssetAnalytics.leaderboard`'s comparator) is *confirmed* by their CF-pushdown fix; hand it over, don't duplicate. See [[bean-index-projection-gap]].

Two things still open and safe for us: (a) the **broad DEX/handle/ledger `ProjectionSeed` bundle gap** (distinct from their holder-count CFs; integration point `RocksDbBackendFactory.java:50` `ProjectionSeed.EMPTY`); (b) **8 `hs_err` crash logs — SIGSEGV in librocksdbjni `FailIfCfHasTs` on ForkJoinPool workers** during the `--backend=rocksdb` preview run = native instability under concurrent access, possibly a bigger readiness blocker than projections.
