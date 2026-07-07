---
type: Report
title: "CntDexExport --token-metadata emit: index-nested-loop → sort-merge join (PRD)"
date: 2026-07-07
---

# CntDexExport `--token-metadata` metadata emit — sort-merge join PRD

> **One line:** the CIP-68 metadata emit resolves ~10.3M mainnet assets by
> `OffHeapIndex.matchesByAsset(referenceNFT)` — a *random* three-store point-join per
> asset into a 487 GB on-disk LSM — which pins the disk at 97 % util / ~178 MB/s and
> emits ~1 MB/min. Replace the per-asset random join with a **sort-merge join**: collect
> the reference keys, sort them into the index's key order, walk the LSM **once** in that
> order, then restore the original asset output order. Output stays byte-identical; disk
> access becomes monotonic-forward, so bandwidth and readahead work *for* us.

All source citations are to **master @ `6a93e2c5b`** (the commit that added the current
gated + parallel emit). Paths are repo-relative under
`bean-index/src/main/java/com/zw3rk/bean/index/` and
`storage/src/main/java/com/zw3rk/bean/storage/` unless noted.

---

## 1. Problem (measured, live)

`CntDexExportMain --token-metadata` folds the settled chain from genesis into the
off-heap analytics index, then emits one `sentry.cnt_asset_metadata` row per
positive-supply asset. The metadata for a CIP-68 user token (labels 222/333/444) is not
minted with the token — it lives in the *inline datum of the reference NFT* (label 100),
which must be followed to its **current** UTxO
(`cnt/Cip68.java:27-35,103-148`). The emit therefore does, per asset:

1. `TokenMetadataResolver.resolve(asset)` (`cnt/TokenMetadataResolver.java:71-79`) —
   CIP-25 first (precedence), and **only if CIP-25 is absent** call
   `Cip68.resolveWithProvenance(index, id, gate)`.
2. `Cip68.resolveWithProvenance` (`cnt/Cip68.java:125-148`) derives the reference asset
   (`referenceAsset`, `cnt/Cip68.java:67-69`) and calls
   `index.matchesByAsset(reference)`.
3. `OffHeapIndex.matchesByAsset` (`OffHeapIndex.java:370-372`) →
   `resolve(byAsset.getAll(assetKey(asset)))`. `getAll` is a point read into the
   `byAsset` LSM store (`assetKey → refKey*`); `resolve` (`OffHeapIndex.java:648-654`)
   then does `matches.get(rk)` per ref, and `decodeMatch` (`OffHeapIndex.java:346-350`)
   **also** does `spentAt.get(refKey)` to determine `isUnspent`.

So each surviving CIP-68 lookup is a **three-store random join**: `byAsset` (by
`policyId‖assetName`), then `matches` (by `refKey`), then `spentAt` (by `refKey`).

**The store is bean's own LSM, not RocksDB.** `OffHeapIndex` opens each map as a
`LsmSortedStore` over immutable `SortedRun`s (memtable → bloom-filtered, mmap'd runs;
`OffHeapIndex.java:156-194`, `storage/…/LsmSortedStore.java:34-52`,
`SortedRun.java:39-63`). The live mainnet store is **487 GB** at
`/srv/bean-index/fg/mainnet-lsm-idx`.

**Why the access is random (the crux).** `refKey = txId(32B) ‖ index(8B, BE)`
(`IndexCodecs.java:34-47`) — the txId is a Blake2b hash, so `matches`/`spentAt` keys are
**uniformly distributed**. Iterating assets in ascending `assetKey` order means each
`matchesByAsset(reference)` reads a *different, unpredictable* `refKey` region of the
487 GB store. Result (measured): the disk (`sdb`) saturates at **97 % util / ~178 MB/s**
but the readahead is nearly all wasted (backward-and-forward head thrash), so output
crawls at **~1 MB/min**.

**Prior fix (master `6a93e2c5b`).** `emitRowsFast`
(`CntAssetMetadataSnapshotProjection.java:150-170`) added two *result-preserving*
optimisations: **(a)** a gate — collect the minted label-100 reference NFTs once from the
single positive-supply scan and skip the `matchesByAsset` read for any reference NFT
absent from that set (`referenceNftGate`, lines 186-194; correct because a never-minted
reference NFT has no live UTxO, so the read would find nothing —
`cnt/Cip68.java:113-137`); **(b)** an 8-way-per-thread parallel, in-order window
(`emitParallelOrdered`, lines 196-224). This *maxed the disk* but did not change the
**pattern** — the surviving reads are still random point-faults, and random I/O on an
HDD is the wall. Parallelism converts a latency-bound serial trickle into a
bandwidth-saturated trickle; it cannot make random reads sequential.

**Sharpening: it is specifically the CIP-68 indirection that randomises.** The emit's
*other* per-asset lookup — CIP-25 via `OnDiskCip25Records.cip25Record(id)` — is keyed by
the **same `assetKey`** the scan iterates in ascending order, and that store is sealed to
one run before the emit (`CntDexExportMain.java:202-204`, `OnDiskCip25Records` is
`LsmSortedStore`-backed, keyed by `assetKey`). So the CIP-25 reads are already
**monotonic** (sequential-friendly). Only the CIP-68 path is random, because it (i)
label-swaps the key (100 vs 222/333/444 sort apart within a policy) and (ii) dereferences
through `refKey = hash` into the biggest store. **This PRD targets exactly that path.**

---

## 2. Goal

Emit the identical `sentry.cnt_asset_metadata` rows, in the identical order, but with the
CIP-68 reference join executed as a **single monotonic (sort-ordered) pass** over the
`byAsset` / `matches` / `spentAt` stores instead of ~N random point joins.

Success criteria:

- **Byte-identical output.** The row set and row order equal the current
  `emitFromOffHeap` output (asset-key scan order). Guarded by the existing equivalence
  tests, extended (§6).
- **Sequential disk.** The join reads each store's key range in ascending order —
  forward-only head movement, readahead hits — instead of random faults.
- **Bounded heap.** The intermediate state (reference-key list + resolved-datum table) is
  a small fraction of the 10.3M assets and is spillable to disk if it ever is not.
- **Order-of-magnitude speedup** on the from-genesis mainnet export's metadata phase
  (§8), with no re-fold of the 487 GB index.

Non-goals: changing the fold, the schema, the merge policy, the CIP-25/26 paths, or the
resolution semantics (CIP-25 precedence, first-unspent-inline-datum wins).

---

## 3. Design — the sort-merge join

The classic **index-nested-loop → sort-merge-join** transformation. Four stages:

### Stage 1 — Collect reference keys (no index reads)

Reuse the single `positiveSupplyAssets()` scan
(`OffHeapIndex.java:585-594`, ascending `assetKey` order) that the emit already performs.
For each asset that is a CIP-67-labelled *user token* (222/333/444) **and** has no CIP-25
record (mirroring the resolver's precedence, `cnt/TokenMetadataResolver.java:75-79`),
derive its reference asset (`Cip68.referenceAsset`, `cnt/Cip68.java:67-69`) and add it to
a **distinct set** of needed reference assets. This is the existing gate set
(`referenceNftGate`, lines 186-194) — a small fraction of 10.3M. No store reads here
beyond the CIP-25 point lookup, which is already in-order (§1).

### Stage 2 — External-sort the reference keys into index key order

Sort the distinct reference `assetKey`s by unsigned-lexicographic byte order (the store's
sort order, `SortedRun.java:44-46`). In-memory when the set fits; spill to a temporary
`SortedRun`/`LsmSortedStore` if it does not (§7). Note: `LsmSortedStore.forEachValueBySortedKeys`
already sorts+dedupes its key argument internally (`LsmSortedStore.java:211-222`), so an
explicit pre-sort is only needed for the spill path.

### Stage 3 — Walk the index once, in key order (the merge)

A **two-level** ordered join, both levels already expressible with existing primitives:

- **Level A (byAsset).** `byAsset.forEachValueBySortedKeys(sortedRefKeys, …)`
  (`LsmSortedStore.java:211-222` → `SortedRun.forEachValueBySortedKeys`,
  `SortedRun.java:289-303`). This walks each run **monotonically** — `lowerBoundFrom(key,
  i)` advances from the previous position (`SortedRun.java:296-298,408-410`), so sorted
  keys become a single forward sweep. Emits `(referenceAssetKey → refKey)` for every UTxO
  holding a needed reference NFT (usually one). Build `refKey → referenceAssetKey`.
- **Level B (matches ⋈ spentAt).** Sort the collected `refKey`s; join them against the
  create store and the spend store in one forward pass. `OffHeapIndex` **already has this
  primitive**: `forEachMatchBySortedRefKeys` (`OffHeapIndex.java:400-414`) walks
  `matchEntries()` and `spentEntries()` (the merged ordered cursors,
  `OffHeapIndex.java:636-642`) against sorted refKeys via `forEachEntryBySortedKeys`
  (`OffHeapIndex.java:416-444`), producing fully-formed `Match`es with spend joined —
  exactly what `resolve`/`decodeMatch` produce per-asset, but sequentially.

For each resulting `Match`, apply the *same* predicate the point path applies
(`cnt/Cip68.java:138-146`): `isUnspent() && datum.kind()==INLINE`, `parseDatum`, and — to
match `matchesByAsset`'s "first match in ascending `refKey` order wins" (`getAll` returns
a `TreeSet` sorted by `refKey`, `LsmSortedStore.java:166-173`) — keep the **first**
qualifying match per reference asset. Record `Cip68.Resolved` (metadata + `referenceSlot`
/ `referenceTxId` / `referenceIndex`, from `Match.createdAt()/ref()`,
`cnt/Cip68.java:142-143`).

### Stage 4 — Restore the original asset output order

Because a reference asset (label 100) and its user token (222/…) sort apart, the join can
not stream rows in output order. Materialise `referenceAssetKey → Cip68.Resolved` into a
table (heap map, or the spill store from Stage 2), then **re-scan `positiveSupplyAssets()`
in its native ascending order** and, for each asset, run the identical
`TokenMetadataResolver` logic but with a `Cip68` resolver that **consults the precomputed
table** instead of hitting the index. Rows are emitted in exactly the asset-key scan order
— byte-identical to `emitParallelOrdered` (which emits in that same order, lines 196-224).

This is the "asset→row table" restoration named in the task; it needs no sort-back.

---

## 4. Feasibility — the primitives already exist

The single most important finding of the source review: **the ordered/merge machinery the
sort-merge needs is already built and used in-tree.**

- `LsmSortedStore.entries()` / `forEach` (`LsmSortedStore.java:279-291`) is a **whole-store
  k-way-merged ordered cursor** across the memtable + every run (`SortedMerge.merge`,
  policy-reduced). So the "efficient whole-store ordered cursor" the task asks about is
  **present, not a gap.**
- `LsmSortedStore.forEachValueBySortedKeys` (`LsmSortedStore.java:204-222`) and
  `SortedRun.forEachValueBySortedKeys` (`SortedRun.java:288-303`) are a **ready-made
  sort-merge-join primitive** — their own Javadoc says "turns many random exact lookups
  into one monotonic pass per run." This is exactly Stage 3 Level A.
- `OffHeapIndex.forEachMatchBySortedRefKeys` + `forEachEntryBySortedKeys`
  (`OffHeapIndex.java:400-444`) are an **existing in-tree sort-merge join** over
  `matches ⋈ spentAt`, already used by `forEachMatchByAssetPrefix`
  (`OffHeapIndex.java:384-389`) and `forEachMatchByRefs` (`OffHeapIndex.java:391-398`).
  This is Stage 3 Level B, verbatim.

**Consequence:** no `storage` module change is required. The only new code is one method
on `OffHeapIndex` (a batched, ordered CIP-68 reference resolver that composes Level A +
Level B), a precomputed-table resolve variant on `Cip68`, and a new emit path on
`CntAssetMetadataSnapshotProjection`. All three live in `bean-index`, reusing storage
primitives that are already covered by tests. This is a *small* change, not a rewrite.

### Cost of the external key sort

Bounded by the *reference* set, **not** by 10.3M. The needed reference assets are the
distinct label-100 assets referenced by present user tokens (the gate set) — a fraction of
the total. Each key is `policyId(28B)‖assetName` (`IndexCodecs.java:60-68`). Even at, say,
3–4 M keys × ~40–60 B, that is a few hundred MB — sortable in-heap, or trivially spillable.
The `refKey` set from Level A is the same cardinality × 40 B.

### Memory bound & spill

Peak heap = reference-key list + `referenceAssetKey → Resolved` table. `Resolved` keeps
only small strings (name/image/mediaType/description + a props map) per resolved CIP-68
asset. Realistically sub-GB. If it is ever not: spill the table to an `LsmSortedStore`
keyed by `referenceAssetKey` (the exact pattern `OnDiskCip25Records` already uses for
CIP-25), and have Stage 4 point-read it in ascending order (which is *also* sequential,
because Stage 4 scans assets in key order). No design change, just a backing swap.

---

## 5. Correctness / equivalence requirements

The change is a pure *access-path* rewrite; the emitted bytes must not move.

1. **Same asset set, same order.** Stage 4 drives off the same `positiveSupplyAssets()`
   list in the same order as `emitParallelOrdered`.
2. **Same CIP-25 precedence.** Stage 1 collects a reference key only when CIP-25 is
   absent, exactly as `TokenMetadataResolver.resolve` gates CIP-68
   (`cnt/TokenMetadataResolver.java:75-79`). (Collecting unconditionally is also safe —
   the extra resolutions are unused — but wastes join work; gate to match.)
3. **Same "first unspent inline datum wins."** Per reference asset, keep the first
   qualifying `Match` in ascending `refKey` order — the order `matchesByAsset` →
   `getAll`'s `TreeSet` yields (`LsmSortedStore.java:166-173`) and `Cip68`'s loop consumes
   (`cnt/Cip68.java:138-146`).
4. **Same provenance fields.** `referenceSlot/referenceTxId/referenceIndex` taken from the
   joined `Match` identically to `cnt/Cip68.java:142-143`.
5. **Same gate semantics.** A reference NFT absent from the index yields `Optional.empty()`
   in both paths (the join simply produces no entry for it).
6. **Datum parse identical.** Reuse `Cip68.parseDatum` unchanged (`cnt/Cip68.java:72-101`).

**Equivalence is provable offline** (per CLAUDE.md "synthetic ground truth"): the existing
`CntAssetMetadataFastEmitEquivalenceTest` already asserts `emitFromOffHeap ≡
emitFromQueryIndex` byte-for-byte over a corpus that covers every source class (CIP-25
only, CIP-26 only, CIP-68 present, CIP-67 orphan with absent reference, self-resolving
reference, burned). Extend it with the sort-merge path as a third equivalent emitter (§6).

---

## 6. Risks

- **Order/first-wins drift** — the highest-value correctness risk. Mitigated by the
  extended equivalence test and by explicitly mirroring `TreeSet(compareUnsigned)` refKey
  ordering. *Adversarial case to include:* a reference asset held by **two** live UTxOs
  where only the higher-`refKey` one has a parseable inline datum → both paths must pick
  the same one.
- **Un-compacted store (multiple runs).** `openExisting` does **not** auto-compact
  (`OffHeapIndex.java:152-154`); the fold calls `compact()` separately
  (`OffHeapIndex.java:197-202`). `forEachValueBySortedKeys` and the merged `entries()`
  cursor both handle N runs correctly, but per-run monotonic sweeps on many runs cost N
  forward passes. **Mitigation:** the from-genesis build compacts to one run per store
  before serving; document that the export expects a compacted (or lightly-runned) index,
  and fall back cleanly otherwise.
- **Level B reads the whole `matches`/`spentAt` store.** `forEachEntryBySortedKeys` walks
  the *entire* merged cursor (`OffHeapIndex.java:416-444`), so Level B's floor is one full
  sequential scan of `matches` + `spentAt` regardless of how sparse the refKeys are. For
  the CIP-68 subset this is acceptable (it is bounded and sequential), but if the reference
  set is very sparse, a `forEachValueBySortedKeys`-style *binary-search-skip* variant over
  `matches`/`spentAt` (seek to each refKey rather than scan all) reads far fewer pages.
  **Recommendation:** offer both and pick by refKey density; start with the skip variant
  (it degrades to a full scan only when dense).
- **No sub-range pruning.** Reference `assetKey`s begin with a policy = Blake2b-224 hash,
  and `refKey`s are txId hashes — both **uniformly** spread the keyspace, so the merge must
  span the whole key range; there is no contiguous "hot" sub-range to restrict to. This is
  an honest ceiling, not a bug: the win is *monotonic* access, not *less* range.
- **CIP-25 spill becomes the next bottleneck?** Unlikely — those reads are already
  in-order (§1) — but if profiling shows otherwise, the same sort-merge trivially applies
  (it is already ordered, so it is a no-op transformation there).
- **Peak heap of the resolved table** — mitigated by the spill fallback (§4).

---

## 7. Alternative analysis

### 7a. RocksDB `MultiGet` (batched point lookups)

RocksDB (`org.rocksdb:rocksdbjni`, used by `RocksDbIndex`) has a native `MultiGet` that,
given sorted keys, coalesces and prefetches per SST. **But it does not apply here**, for a
decisive reason: *the export index is bean's own LSM, not RocksDB.* To use `MultiGet` you
would have to **also** build and maintain a RocksDB copy of the 487 GB index — doubling
storage and fold time — which is precisely what ADR-0022/0011 chose *against*.

And within bean's LSM, "MultiGet" **is** the sort-merge we propose:
`forEachValueBySortedKeys` already *is* the sorted-batch coalesced read
(`LsmSortedStore.java:204-222`). There is no smaller change that "captures most of the win"
— the smaller change (sort the reference keys, batch them through
`forEachValueBySortedKeys`) is literally Stage 3. So the MultiGet idea, honestly followed,
**converges on this PRD**. (Aside: `RocksDbIndex` does not even use `MultiGet` today — grep
confirms zero occurrences; every query is iterator+`get`, and `matchesByAsset` is
`synchronized`, `RocksDbIndex.java:966-968`, which would serialise any batch.)

### 7b. Back the export index with RocksDB instead of the hand-rolled LSM

Rejected. (1) **Doubles the 487 GB** and adds a full second build. (2)
`RocksDbIndex.matchesByAsset` is `synchronized` (`RocksDbIndex.java:966-968`) — the whole
query surface serialises, killing the parallelism the current emit relies on. (3) It
**violates ADR-0022's rationale**: bean built its own LSM so the from-genesis fold is
*sequential-write, CPU-bound, flat-heap* (`storage/…/LsmSortedStore.java:34-52`;
ADR-0022 §Context — the fold must not random-fault ≫ RAM or rehash). RocksDB adds write
amplification, background compaction contention, and (per project memory) native
concurrency `SIGSEGV` risk + a projection-degradation-on-reopen bug. (4) It buys nothing
the in-LSM sort-merge does not already buy. ADR-0022 explicitly keeps RocksDB as a *studied
peer* (Amaru uses it), not bean's path.

### 7c. Sibling approach — a CIP-68 side-index built during the fold

(A separate agent is speccing this.) Maintain, incrementally during the fold, a small
`referenceAsset → current-inline-datum` (or `userToken → resolved-metadata`) side-index,
rollback-aware (a moved/re-minted reference NFT updates it). The emit then becomes O(assets)
*in-order* reads of a **small** side-index with **no join at all**.

- **Side-index wins** when the export is run **repeatedly** and/or CIP-68 metadata is
  served **live** (e.g. `ScanAssetApi`): the join cost is paid once, amortised into the
  fold, and every subsequent read is trivial. It is the better *steady-state* answer.
- **Sort-merge wins** when you want a **one-shot fix to the existing 487 GB store without
  re-folding**, with **no new fold-time state** and **no rollback bookkeeping**, reusing
  primitives that already exist and are tested. It is the better *right-now* answer and
  carries far less correctness surface (no incremental-maintenance/rollback bugs).

They are **complementary, not exclusive**: ship sort-merge now (fixes the current export
against the store as it already sits on disk); adopt the side-index if repeated exports or
live CIP-68 serving justify the fold-time investment. Both must pass the same
byte-identical equivalence gate, so one can replace the other transparently.

---

## 8. Realistic speedup estimate

- **Today:** ~1 MB/min output, disk-random-bound. A from-genesis mainnet metadata phase at
  that rate is effectively days.
- **Sort-merge floor (dense/full-scan Level B):** one sequential pass of the relevant
  stores. At the *same* ~178 MB/s the disk already sustains, a full sequential read of the
  487 GB store is ≈ 46 min; the metadata phase touches `byAsset` + `matches` + `spentAt`
  (a subset of the 487 GB), so the realistic floor is **tens of minutes**.
- **Sort-merge with binary-search-skip (sparse Level B):** reads only the pages around each
  needed key, in monotonic-forward order — **less** than a full scan, bounded by the
  reference-set size.

Either way the transformation is a **1–2 order-of-magnitude** improvement (days → tens of
minutes), because it converts random HDD seeks (where 97 % util buys ~0 useful throughput)
into monotonic sweeps (where the same util buys full bandwidth and readahead hits). The
speedup is a *pattern* change, not a constant-factor tune — which is why the prior
parallel fix (`6a93e2c5b`) could saturate the disk yet not move the needle.

No sub-range pruning is available (§6, uniform hash keyspace), so the win is entirely from
sequentiality, not from reading less range.

---

## 9. Recommendation

**Implement the sort-merge join (Stages 1-4) now, in `bean-index`, reusing the existing
`forEachValueBySortedKeys` / `forEachMatchBySortedRefKeys` primitives.** It is the smallest
change that fixes the *pattern* (not just saturates the disk), requires **no `storage`
change and no re-fold**, keeps output byte-identical (guarded by the extended equivalence
test), and honours ADR-0022/0011 (stays on bean's LSM).

- **vs. RocksDB `MultiGet`:** not smaller — on bean's LSM it *is* the sort-merge; on a
  RocksDB copy it doubles 487 GB. Rejected as a distinct option.
- **vs. RocksDB-backed index:** rejected — violates ADR-0022, serialises queries, adds
  operational weight for no gain.
- **vs. CIP-68 side-index:** complementary. Prefer the side-index as the *steady-state*
  layer if exports are repeated or CIP-68 is served live; the sort-merge is the immediate,
  low-risk, re-fold-free fix and the correctness reference either way.

Phased implementation, files, APIs, and tests: see
[`cntdex-emit-sort-merge-plan.md`](cntdex-emit-sort-merge-plan.md).
