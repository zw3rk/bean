---
type: ADR
title: "ADR-0030 — Analytics-index LSM (sequential, HDD-capable, CPU-bound build)"
---

# ADR-0030 — Analytics-index LSM (sequential, HDD-capable, CPU-bound build)

- **Status:** Accepted — **implemented** (#149 `SortedRun` · #150 `SortedMemtable` · #151
  merge/compaction + operators · #152 `LsmSortedStore` engine · #153 `OffHeapIndex` swap, gated by
  the `OffHeapIndex == InMemoryIndex` differential test). Mainnet build on the HDD pending (#154).
  Supersedes [ADR-0024](0024-growable-off-heap-maps.md) alternative 6 ("an LSM index… out of scope").
- **Date:** 2026-06-25
- **Related:** [ADR-0024](0024-growable-off-heap-maps.md) (the hash index this replaces for the
  from-genesis build), [ADR-0022](0022-layered-utxo-storage-engine.md) (the existing **UTxO** LSM —
  `LsmUtxoStore`/`MemTable`/`UtxoRun`/`Segment`/`BloomFilter` — whose patterns + `BloomFilter` we
  reuse), #144–#148 (the hash-index performance arc),
  [index-build-performance](../research/genesis-sync/index-build-performance.md) (the measured RCA).

## Context

The from-genesis analytics index (`OffHeapIndex`, [ADR-0021](0021-indexer-memory-rca.md)) is a set of
15 open-addressing `OffHeapHashMap`s. The hash index is the wrong structure for the **full-history
mainnet build on RAM/disk-constrained hardware**, for two measured reasons:

1. **RAM-bound tail (#144–#148).** A hash table scatters writes uniformly (`hash(key) & mask`), so it
   has **no locality**. Once it exceeds RAM every insert page-faults, and every `grow()` rehash
   re-scatters all keys (O(table) random I/O). On idx the build decayed from ~1,200 → ~230 blk/s and
   kept falling as the index sank below RAM; #148 (a layout change to cut head-reads) made it *worse*
   by doubling the table — proving the wall is structural, not tunable.
2. **It does not fit the affordable disk.** Measured at 58.9 %, the mainnet index is **190 GB** and
   still in its fastest-growing eras (Alonzo→Conway; `byAsset` 24 GB + `byPolicy` 23 GB from millions
   of native assets, `matches` 53 GB, `spentAt` 22 GB) — extrapolating to **~400–500 GB**. idx's
   **SSD is 438 GB** (shared with production); the **HDD has 5.3 TB** but is far too slow for the hash
   index's *random* access (#144: 140 blk/s on the HDD). So the hash index needs the SSD (too small)
   and can't use the HDD (too slow). The full mainnet index is **infeasible on this box**.

**The common cause is random I/O.** Only **sequential** I/O is both fast on the big HDD *and*
RAM-size-independent. An LSM is the structure that turns random writes into sequential ones.

## Decision

Build an **analytics-index LSM**: writes buffer in a sorted in-RAM **memtable**, flush as immutable
sorted **runs** (sequential), and **compact** by k-way merge (sequential). The build becomes
**CPU-bound regardless of size** (sort + serialize), with **no rehashes**, and its I/O is sequential
so it **runs on the 5.3 TB HDD** — removing both walls at once.

**Why this index is *easier* than a general LSM.** 13 of the 15 maps are **append-only with unique
keys** (each output/tx/witness indexed once) — so **no tombstones, no MVCC, no newest-wins conflict**.
It is closer to *external sort + merge into sorted segments* than to a mutable RocksDB. Mapping:

| Map kind | maps | LSM treatment |
|---|---|---|
| **Append-only unique KV** | `matches`, `spentAt`, `txById`, `datumByHash`, `scriptByHash` | sorted `key→value`; pure merge |
| **Multimap** | `byAddress`, `by{Payment,Stake}Cred`, `byAsset`, `byPolicy`, `by{Creating,Spending}Tx`, `metadataBySlot` | composite key `prefix‖value`; `getAll` ⇒ **range scan** over the prefix |
| **Accumulator** | `assetSupply` (sum), `assetFirstMint` (keep-min) | a **merge operator** applied at compaction |

A bonus falls out: `assetSupply.get` during ingest is the fold's **only** hot-path read-modify-write
(a random read per mint). Recasting it as "append `(asset → +amount)` delta, sum at compaction"
makes the fold **100 % append, zero reads** — the one thing that still faults under #148 disappears.

**Reuse, not refactor.** `BloomFilter` is already generic — reuse directly. The run/memtable/merge
*patterns* come from the UTxO LSM, but its key is a fixed `UtxoKey` and it carries UTxO-only semantics
(tombstones, newest-wins, rollback window, `BaseFloor`). We **build a parallel generic `byte[]`-key
core** and leave `LsmUtxoStore` untouched — the live UTxO path is too important to refactor under this
work. A later unification (extract a shared `byte[]`-key core) is possible but explicitly out of scope
here.

## Design

- **`SortedStore`** — the new backing interface, mirroring today's surface so `OffHeapIndex`'s fold
  logic is unchanged: `put(key,val)` (unique KV), `add(key,val)` (multimap → stores `key‖val`),
  `merge(key,val,op)` (accumulators), `get`, `getAll`, and a new `rangeScan(prefix)`.
- **Run (SSTable)** — sorted `key‖value` records + a sparse block index + a `BloomFilter` + a footer;
  built from a sorted iterator (sequential write). Ported/generalized from `UtxoRun`.
- **Memtable** — a sorted in-RAM buffer (skip-list or sort-on-flush); flush to a run at a size budget.
- **Compaction** — heap-based **k-way merge** of runs (+ memtable). Unique maps just dedup;
  accumulators apply their merge op. For build-once: a **final full-merge per map** ⇒ one segment
  (point lookup = bloom + binary search; range scan = one sorted scan). Optional tiered merge during
  the build to bound run count.
- **Build flow:** fold → 15 memtables → sequential run flushes → (optional tiered) compaction → final
  merge. CPU-bound; bounded RAM (15 × ~64–256 MB memtables).
- **Serve flow:** point lookup = bloom-skip across runs + binary search (≈1 effective disk read after
  final-merge); multimap query = prefix range scan (contiguous, *better* than today's `recPtr`
  chain-walk).

## Trade-offs vs the hash index (ADR-0024)

| | hash (ADR-0024) | LSM (this) |
|---|---|---|
| write pattern | **random** (faults ≫ RAM) | **sequential** (RAM-independent) |
| build regime | RAM-bound tail + rehash stalls | **CPU-bound, flat** |
| disk | needs the SSD (too small) | **runs on the HDD** (5.3 TB) |
| point lookup | O(1) cached probe | bloom + binary search (≈1) |
| multimap query | `recPtr` chain (scattered) | **sorted range scan** |
| fold reads | `assetSupply.get` faults | **zero** (delta + sum-merge) |
| write volume | 1× + rehashes | ~2× (compaction), but sequential |
| complexity | low | **higher** (memtable/run/merge/compaction) |

## Alternatives considered

1. **Stay on the hash index + bigger box.** Works with ≥128 GB RAM + ≥500 GB SSD; no new code. But
   needs hardware we don't have on idx, and the SSD-size wall remains anywhere the index ≫ SSD.
   Rejected as the *general* answer; remains the right answer *if* such a box is provided.
2. **Drop the heavy asset secondaries** (`byAsset`/`byPolicy`, ~47 GB). Shrinks the index but removes
   real query capability (asset/policy lookups). Rejected — it mutilates the product to fit the disk.
3. **Refactor the UTxO LSM to be generic** instead of a parallel core. DRY, but refactors the live
   UTxO path under unrelated work. Rejected for now (deferred unification).
4. **Embed RocksDB (JNI) / a third-party LSM.** Mature + tuned, but a heavy native dependency against
   the project's "build our own storage; crypto is the only runtime dep" policy, and its merge
   operators / iterators don't fit our value codecs cleanly. Rejected.
5. **External sort + static segments, no incremental layer.** Simplest for build-once, but the live
   tip follow needs incremental writes — which is the memtable+flush of an LSM anyway. The LSM is the
   superset; we build it.

## Consequences

- The full mainnet index **fits the HDD and builds CPU-bound** — the from-genesis goal becomes
  feasible on idx (and far faster on any box).
- `OffHeapIndex` swaps its 15 backing fields from `OffHeapHashMap` to `SortedStore`; the fold logic is
  unchanged. The **`OffHeapIndex == InMemoryIndex` differential test is the correctness gate** for the
  swap (every query must still agree).
- `OffHeapHashMap` stays for any in-RAM-fitting use; it is no longer the from-genesis build path.
- Single-threaded fold ownership still holds; the live tip continues on the on-heap `InMemoryIndex`.
- New tuning knobs (memtable size, compaction fanout, bloom bits, block size) — defaulted, documented.
- Crash mid-build ⇒ re-fold (a manifest tracks runs; a build is rebuildable, not resumable) — same
  posture as today.

## Results — mainnet build (2026-06-25, idx HDD)

Built the full-history mainnet from-genesis index on the 5.3 TB HDD. The headline confirms the
premise: **TOTAL 488.4 GB — it does not fit the 438 GB SSD**, so the hash index was never an option
on this box.

- 13,587,028 blocks → tip slot 190,651,188. **matches = 350,427,740** (UTxO history, 173.7 GB);
  secondary-index refs **3,284,018,639** across 355 M keys (302 GB); `byAsset` alone is **1.13 B
  refs / 109.7 GB** (mainnet's native assets); txById 121.9 M, datums 35.0 M, scripts 318 K.
- **Build time:** ~3.3 h backfill + ~4.5 h compaction. The LSM raced the light eras at **~31,000
  blk/s on the HDD** (vs the hash fold's 230–1,000 blk/s page-fault crawl on the *SSD*), CPU/serial-
  bound through the dense eras.
- **RCA #154 — truly write-only.** The build stalled at 46 %: `spendOutput`'s per-spend
  `matches.containsKey` random-read the matches runs (sdb 96.9 % util, 1,639 seeks/s). Dropped the
  always-true guard (a from-genesis fold's every spent output was created); an orphan stays invisible
  via `matches.get`. Regression `OffHeapIndexTest.spendOfAnUncreatedOutputStaysInvisible`.
- **#155 closed — compaction is volume-bound, not seek-bound** (large ~500 KB sequential reads at
  ~93 MB/s); tiered/bounded-fan-in compaction would add passes, not help.
- **#157 — serve without rebuild.** `OffHeapIndex.openExisting(dir)` reopens each map's manifest (one
  compacted run) + restores the tip persisted by `compact()`; `BeanIndexMain --off-heap-serve <dir>`
  serves it with no fold. Needs a distinct `--kupo-port` when production indexers are co-resident (a
  `BindException` is why the build's auto-serve crashed). Test
  `reopenExistingServesTheBuiltIndexWithoutRebuilding`.
- **Open (gated, #156):** async/pipelined flush (the serial read→process→flush cycle idles CPU and
  disk in turns) + run prefix-compression (the multimap key-repetition makes the LSM ~13 % bigger
  than the #136 hash layout).
