---
type: Plan
title: "CntDexExport --token-metadata: CIP-68 reference-NFT side-index (PRD)"
date: 2026-07-07
---

# CntDexExport `--token-metadata` — CIP-68 reference-NFT side-index (PRD)

> **One line.** Stop random-probing the 487 GB off-heap `matches`/`byAsset`/`spentAt`
> store once per asset to resolve CIP-68 metadata at emit time; instead capture a tiny
> `referenceNFT → current inline-datum` map **during the fold that already runs**, and let
> the emit resolve CIP-68 from that cache-resident map. Same rows, zero 487 GB random reads.

Sibling document: [cntdex-emit-side-index-plan.md](cntdex-emit-side-index-plan.md) (phased
implementation + tests). A separate agent is speccing the **sort-merge** alternative; §7 weighs
side-index vs sort-merge vs RocksDB.

---

## 1. Problem (measured, live)

`CntDexExportMain --token-metadata` emits one `cnt_asset_metadata` row per positive-supply asset.
For every asset it resolves token metadata through
`TokenMetadataResolver.resolve` — and CIP-68 resolution issues a **random point lookup** into the
off-heap index:

- `TokenMetadataResolver.resolve` calls `Cip68.resolveWithProvenance(index, id, gate)` for any asset
  that has no CIP-25 record
  (`bean-index/src/main/java/com/zw3rk/bean/index/cnt/TokenMetadataResolver.java:75-78`).
- `Cip68.resolveWithProvenance` calls `index.matchesByAsset(reference)` for the label-100 reference
  NFT and scans for the first unspent, inline, parseable datum
  (`bean-index/src/main/java/com/zw3rk/bean/index/cnt/Cip68.java:125-148`).
- On the off-heap backing, `matchesByAsset` is
  `resolve(byAsset.getAll(assetKey(asset)))` → for each returned refKey a random
  `matches.get(rk)` **plus** a random `spentAt.get(rk)`
  (`bean-index/src/main/java/com/zw3rk/bean/index/OffHeapIndex.java:370-372`, `648-654`,
  `346-350`). Those three stores are the from-genesis LSM
  (`OffHeapIndex → LsmSortedStore → SortedRun`, ADR-0030/[lode/decisions/0030-analytics-index-lsm.md]),
  **not** RocksDB.

The store is ~**487 GB** (ADR-0030 sized it at 58.9 % as `matches` 53 GB + `byAsset` 24 GB +
`byPolicy` 23 GB + `spentAt` 22 GB, extrapolating to 400–500 GB;
[lode/decisions/0030-analytics-index-lsm.md]). Random point lookups over ~10.3 M mainnet assets
saturate the disk: **`sdb` 97 % util, ~178 MB/s, ~1 MB/min of output**. The wall is **random I/O over
487 GB**, not CPU.

### 1.1 What the prior fix already did (and why it is not enough)

`master 6a93e2c5b` (`emitRowsFast`) added two result-preserving optimisations to the off-heap path
(`CntAssetMetadataSnapshotProjection.java:129-194`):

1. **Gate the CIP-68 lookup.** Collect the minted label-100 reference NFTs once (in-memory
   `HashSet` from the single positive-supply scan), and skip `matchesByAsset` for any asset whose
   reference NFT is absent — the read would return nothing anyway
   (`CntAssetMetadataSnapshotProjection.java:186-194`, gate honoured in `Cip68.java:135-137`).
2. **Parallelise the residual lookups.** A bounded platform-thread pool keeps many random reads
   outstanding, draining through an in-order window so output stays deterministic
   (`CntAssetMetadataSnapshotProjection.java:196-224`).

This **maxed the disk** but did not shrink the work: every asset whose reference NFT *was* minted
still costs random reads across the 487 GB store, and reference NFTs number in the (many) hundreds of
thousands to millions. Random I/O over 487 GB is the wall the gate + parallelism cannot move.

---

## 2. Goal

Eliminate the 487 GB random reads from the CIP-68 leg of the metadata emit, with **byte-identical**
`cnt_asset_metadata` output, by resolving CIP-68 from a small, cache-resident
`referenceNFT → current inline datum (parsed)` map built **incrementally during the from-genesis
fold that CntDexExport already runs**.

- **In scope:** the `--token-metadata` full export (`!--cnt-only`, `--off-heap-index`, from-genesis
  ImmutableDB fold). This is the mainnet path that hurts.
- **Out of scope:** the live rollback-aware index (`InMemoryIndex`) and its `AssetMetadataProjection`;
  the `--cnt-only` metadata path (no fold runs there — see §6.5); DEX rows; CIP-25 (already spilled)
  and CIP-26 (already in-memory).
- **Non-goal:** changing the merge policy of `TokenMetadataResolver` (CIP-25 before CIP-68, CIP-26
  fills gaps — `TokenMetadataResolver.java:29-36, 71-155`). The side-index feeds the **same**
  resolver the **same** CIP-68 `Resolved` it would have gotten from `matchesByAsset`.

**Success predicate:** for a from-genesis mainnet export, the emitted JSONEachRow lines are identical
to the current `emitFromOffHeap` output (an offline equivalence gate over a synthetic corpus that
exercises every source class — §5.3), and the emit no longer issues random reads into
`matches`/`byAsset`/`spentAt` for CIP-68 (only the existing single sequential `positiveSupplyAssets`
scan remains).

---

## 3. What CIP-68 resolution actually reads (so the side-index stores only that)

Grounding the value schema in the exact reads, so the map is minimal (the same discipline
`OnDiskCip25Records` uses for CIP-25 — `OnDiskCip25Records.java:122-131`).

`Cip68.resolveWithProvenance` returns `Optional<Cip68.Resolved>` where
`Resolved = (Cip68Metadata metadata, long referenceSlot, byte[] referenceTxId, long referenceIndex)`
(`Cip68.java:40-58, 138-147`). From that, `TokenMetadataResolver` reads **only**:

| Field read | Source in resolver |
|---|---|
| `cip68.name()` | `TokenMetadataResolver.java:88` |
| `cip68.description()` | `:93` |
| `cip68.image()` | `:116` |
| `cip68.mediaType()` | `:120` |
| `cip68.properties().isEmpty()` (non-empty flag only) | `:125` |
| `Resolved.referenceSlot` (only if no CIP-25 record) | `:149` |
| `Resolved.referenceTxId` (hex) | `:153` |
| `Resolved.referenceIndex` | `:154` |

**Note:** CIP-68 does *not* contribute `ticker` / `decimals` / `url` — those come only from CIP-25 /
CIP-26 (`:95-112`). So the side-index value is a tiny fixed record:

```
name?, image?, mediaType?, description?   // 4 nullable UTF-8 strings
propertiesNonEmpty                        // 1 bit
referenceSlot (u64), referenceTxId (32B), referenceIndex (u64)  // provenance
```

The metadata is produced by `Cip68.parseDatum(inlineBytes)` — a deterministic decode of
`#6.121([metadata_map, version, extra])` (`Cip68.java:72-101`). The side-index can either store the
**raw inline bytes** and call `parseDatum` at emit (maximally faithful), or **parse once during the
fold** and store the reduced record above (smaller). §4.3 recommends parse-once.

---

## 4. Design — the CIP-68 reference-NFT side-index

### 4.1 Where it hooks (the fold already runs)

`CntDexExportMain` drives a from-genesis fold over the settled `ImmutableDb` for the DEX projection
*and* the CIP-25 spill, in a single per-block consumer
(`CntDexExportMain.java:179-191`):

```java
runDexBackfill(db, block -> {
    if (replayMemoryIndex != null) replayMemoryIndex.apply(block);
    if (assetMetadata != null)     assetMetadata.apply(block);   // OnDiskCip25Records CIP-25 spill
    dexProjection.apply(dexContext, block, projectionSink);
}, blockRange);
```

`runDexBackfill` with no range is `ImmutableDbBackfill.run(...)` over the **entire** immutable DB
(`CntDexExportMain.java:542-546`) — i.e. genesis → settled tip, **append-only, no rollbacks**
(the immutable DB is below the rollback horizon; `OffHeapIndex` relies on the same invariant —
`OffHeapIndex.java:64-78`). The side-index adds **one line** to this consumer:

```java
    if (refTracker != null)        refTracker.apply(block);      // NEW: CIP-68 reference NFTs
```

### 4.2 What `apply(block)` does

Reuse the **existing** projection so create/spend semantics match the off-heap index exactly
(reuse-existing-components): iterate `BlockProjector.project(block)`
(`bean-index/src/main/java/com/zw3rk/bean/index/BlockProjector.java:40-52`) and switch on:

- **`CreateOutput(match)`** (`BlockProjector.java:139-162`): if `match.datum().kind() == INLINE` and
  the datum parses (`Cip68.parseDatum(match.datum().inline())` non-empty), then **for each asset in
  `match.assets()` whose asset name is CIP-67 label 100**
  (`Cip67.labelOf(name) == LABEL_REFERENCE_NFT`, i.e. the `0x000643b0…` prefix —
  `Cip67.java:36, 89-106`), record a candidate keyed by `(referenceAssetId, refKey)`:
  `Resolved(parsedMetadata, match.createdAt().slot(), match.ref().txId(), match.ref().index())`.
  Non-inline / unparseable / non-label-100 outputs are ignored — `Cip68` would skip them anyway
  (`Cip68.java:138-146`), so ignoring them is byte-identical.
- **`SpendOutput(ref, …)`** (`BlockProjector.java:73-77`): if `refKey(ref)` is a tracked reference
  candidate, remove it (its holding UTxO was consumed → no longer the live reference UTxO).

The `matches`/`spentAt` of `OffHeapIndex` are `refKey → …` keyed with `refKey = txId(32) ‖ index(u64 BE)`
(`IndexCodecs.java:33-42`); we key the tracker by the same `refKey` bytes so the tie-break in §4.4 is
identical to the off-heap iteration order.

### 4.3 Data structure (recommended: exact in-memory tracker, spill fallback)

Two in-memory maps (bounded by the number of **live** reference NFTs, not all assets):

- `Map<ByteArrayKey /*refKey*/, RefEntry>` `tracked` — for O(1) spend removal. `RefEntry` carries the
  reference `assetKey` (for cross-removal) + the reduced `Resolved` record from §3.
- `Map<ByteArrayKey /*assetKey*/, TreeMap<ByteArrayKey /*refKey, unsigned*/, Resolved>>`
  `liveByAsset` — the per-reference-asset candidate set, ordered by `refKey` ascending.

At emit, the side-index exposes `Optional<Cip68.Resolved> resolve(AssetId userToken)`:
`reference = Cip68.referenceAsset(userToken)` (`Cip68.java:66-69`); look up
`liveByAsset.get(assetKey(reference))`; return `firstEntry().getValue()` (the **min-refKey** live
candidate) or empty. Because only inline+parseable candidates are stored, `firstEntry` = the exact
winner `matchesByAsset` iteration would pick (§4.4).

Store the **parsed reduced record** (parse-once at create), not raw datum bytes: it is smaller (§6.2)
and moves the `parseDatum` cost off the emit hot path onto the fold (which is CPU-bound and already
touching every block).

**Spill fallback.** If the map exceeds a configurable heap budget, spill to the same on-disk LSM
pattern `OnDiskCip25Records` uses (`LsmSortedStore.create(...)` with a bloom-filtered, sequentially
flushed run — `OnDiskCip25Records.java:80-99`, ADR-0030). The spill needs the create/spend lifecycle,
so it is the filtered-sub-index variant in the plan (§Plan Phase 4). A spilled reference map is still
a **small** store (reference NFTs ≪ all UTxOs) that fits in page cache — a 487 GB → ~single-digit-GB
reduction, so even the fallback is a decisive win.

### 4.4 How the emit consumes it (byte-identical wiring)

Add a functional interface `Cip68ReferenceSource { Optional<Cip68.Resolved> resolve(AssetId user); }`
and give `TokenMetadataResolver` an optional field. When present, the resolver calls
`cip68Source.resolve(id)` **instead of** `Cip68.resolveWithProvenance(index, id, gate)`
(`TokenMetadataResolver.java:75-78`). Everything downstream — the merge policy, provenance tags, the
`Resolved` fields consumed — is unchanged, so `CntAssetMetadataRows.row(...)` emits identical JSON.

`CntAssetMetadataSnapshotProjection.emitRowsFast` builds the resolver with the side-index source
instead of the `referenceNftGate` predicate (`CntAssetMetadataSnapshotProjection.java:150-159`). The
asset enumeration stays `index.positiveSupplyAssets()` — a **single sequential** scan of
`assetSupply` (`OffHeapIndex.java:585-594`), which is not a random read and is already how
`emitRowsFast` gets its list. **Result: the CIP-68 leg touches the 487 GB store zero times.**

---

## 5. Correctness, rollback, equivalence

### 5.1 Does it reproduce `matchesByAsset` at the settled tip? (byte-identical)

`matchesByAsset(reference)` on the off-heap backing returns matches in **ascending `refKey`
(unsigned) order**, because `LsmSortedStore.getAll` collects values into a
`TreeSet<>(Arrays::compareUnsigned)` (`LsmSortedStore.java:166-173`) and `refKey = txId ‖ index`
(`IndexCodecs.java:33-42`). `Cip68.resolveWithProvenance` then takes the **first** match that is
`isUnspent() && datum.kind()==INLINE && parseDatum` succeeds (`Cip68.java:138-146`). So the winner is
the **min-refKey, unspent, inline, parseable** UTxO holding the reference NFT.

The side-index reproduces this exactly: it keeps only unspent (spend-removed) inline-parseable
candidates, keyed by the same `refKey` bytes in a `TreeMap` (unsigned order), and returns
`firstEntry()`. A smaller-refKey candidate that `Cip68` would have *skipped* (non-inline or
unparseable) is never stored, so ignoring it is correct. **Under the CIP-68 quantity-1 reference-NFT
convention there is exactly one live candidate, so the tie-break is moot; the min-refKey rule makes
it byte-identical even for the adversarial multi-live-candidate case.**

> **Existing subtlety we must respect (do not regress).** The two `QueryIndex` backends order
> `matchesByAsset` *differently*: `OffHeapIndex` by `refKey` (above), but `InMemoryIndex` by
> `MATCH_ORDER = comparing(createdAt).thenComparing(ref)`
> (`InMemoryIndex.java:772, 777-778`). So the *current* "byte-identical" claim between the ungated
> reference path (`emitFromQueryIndex`, InMemory) and `emitRowsFast` (OffHeap) already holds only
> under the quantity-1 invariant. **The side-index must match the OffHeap `refKey` order** (the
> production path being optimised), which it does — so the equivalence gate is against
> `emitFromOffHeap`, not the InMemory path.

### 5.2 Rollback / reorg

None to handle. The fold is over the **settled** `ImmutableDb` (append-only, below the rollback
horizon — `CntDexExportMain.java:542-546`, `OffHeapIndex.java:64-78`). Unlike `AssetMetadataProjection`,
which is rollback-aware with an undo journal for the *live* index
(`AssetMetadataProjection.java:168-189`), the export tracker needs **no undo log** — exactly like
`OnDiskCip25Records`, which also drops rollback support for the settled fold
(`OnDiskCip25Records.java:54, 93-99`).

### 5.3 Equivalence gate (offline, CI-able — the synthetic-ground-truth ethos)

Model it on `CntAssetMetadataFastEmitEquivalenceTest`
(`bean-index/src/test/java/com/zw3rk/bean/index/CntAssetMetadataFastEmitEquivalenceTest.java`):
build an `OffHeapIndex` + `OnDiskCip25Records` **and** the side-index from one block corpus, then
assert the side-index emit's JSON lines equal the current `emitFromOffHeap` lines. Extend the corpus
to cover the CIP-68 lifecycle the current test omits: a reference NFT **moved** (spend old UTxO,
create new with updated datum) — the winner must be the current UTxO; a reference NFT **burned/spent
to nothing** — falls through to CIP-26; an **unparseable** inline datum — skipped; and (adversarial)
a reference NFT held by **two simultaneous live UTxOs** with different datums — the min-refKey one
wins in both paths. See the plan §5.

### 5.4 Tip-skew honesty

The asset list (`positiveSupplyAssets`) comes from the **reopened off-heap index** (built by a prior
`--from-genesis` run), while the side-index is built by **this** export's fold. If the `ImmutableDb`
advanced between the two builds, the two can disagree at the margin. **This skew already exists and is
accepted** for the CIP-25 spill (`OnDiskCip25Records` is fold-built and merged with off-heap
`positiveSupplyAssets` — `CntDexExportMain.java:104, 179-218`), so the side-index inherits exactly the
same, bounded skew profile. Operational invariant to document: run the export's fold over the **same**
settled `ImmutableDb` the off-heap index was built to (already the norm).

---

## 6. Sizing — does it fit in RAM?

### 6.1 How many CIP-68 reference NFTs on mainnet?

No authoritative in-repo count exists (searched `lode/` + tests). Order-of-magnitude reasoning: total
native assets ≈ 10.3 M; CIP-68 (label-100) reference NFTs are a **subset** — ada-handle migrations,
CIP-68 NFT/RFT collections, some fungible projects. Plausible range **10^5 – ~2×10^6**. This is a
**sizing risk to confirm empirically** (a one-shot `positiveSupplyAssets` scan counting
`Cip67.labelOf == 100` gives the exact count for free — plan §1).

### 6.2 Memory math

Reduced record (§3): 4 short UTF-8 strings (name ~tens of B, image URI ~50–100 B, mediaType ~10–30 B,
description 0–200 B) + 1 flag + slot(8) + txId(32) + index(8). Serialized ≈ **200–400 B**; as live
Java objects in two maps ≈ **~400–700 B** with overhead.

| # reference NFTs | reduced (in-heap) | raw datum (in-heap) |
|---|---|---|
| 100 k | ~0.05 GB | ~0.1 GB |
| 1 M | ~0.5 GB | ~1 GB |
| 2 M | ~1.2 GB | ~3 GB |

**Reduced-record in-heap fits the "a few GB heap" budget across the plausible range.** Raw-datum
in-heap is borderline at the top end → another reason to store the reduced record (parse-once). If the
empirical count is at the high end or a fatter datum distribution shows up, the §4.3 spill fallback
keeps heap flat by construction (bounded memtable, ADR-0030) at the cost of small-store point lookups
— still a 487 GB → few-GB win.

### 6.3 Fold cost (does building it slow the fold?)

The tracker adds **one `BlockProjector.project(block)` pass** per block (CPU, no I/O) plus small map
ops. `BlockProjector.project` is O(tx/outputs) — the same order the DEX projection and CIP-25 spill
already pay. In the off-heap export path `replayMemoryIndex` is null, so this is a genuinely new pass;
its CPU cost is trivial next to the **hours of 487 GB random I/O it removes**. If profiling ever shows
it matters, fuse the tracker into an existing pass (the CIP-25 spill already iterates the block). Net:
the fold stays CPU-bound; the emit goes from disk-bound to RAM-bound.

---

## 7. Alternatives weighed (adversarial)

### 7.1 Sort-merge sequential scan (the sibling spec)

Instead of a side-index, collect all reference asset keys, sort them, and do **one sequential merge
pass** over `byAsset` → `matches` + `spentAt` at emit time — the repo already has the primitives
(`OffHeapIndex.forEachMatchBySortedRefKeys` / `forEachEntryBySortedKeys` /
`LsmSortedStore.forEachValueBySortedKeys` — `OffHeapIndex.java:391-444`, `LsmSortedStore.java:204-222`).

| | Side-index | Sort-merge |
|---|---|---|
| 487 GB bytes read for CIP-68 | **~0** (only the existing `positiveSupplyAssets` scan) | one **sequential** pass over `matches`+`spentAt`+`byAsset` (must read the whole `matches` file; can't skip non-reference records) |
| Fold change | **yes** (one line + a tracker) | **none** (pure emit-side) |
| Correctness argument | min-refKey tie-break + tip-skew (both handled, §5) | trivial — reads the *same* matches, just sorted |
| Heap | small map (or spill) | streamed, bounded |
| Wins when | export re-runs / speed matters; the fold already runs | one-off; want zero fold risk + obvious correctness |

**Verdict:** side-index is **faster** (it never touches the 487 GB store) and cheap because the fold
already runs; sort-merge is **simpler and self-evidently correct** but pays one sequential ~487 GB
pass (~45 min+ at 178 MB/s sequential, most of it non-reference `matches` bytes). They are
complementary: **ship the side-index for speed; keep sort-merge as the fallback and as the equivalence
oracle** (run both once, diff the rows — the ultimate byte-identical proof, sort-merge being
"read the same matches in a different order").

### 7.2 RocksDB / MultiGet

Two distinct RocksDB angles, both weaker here:

1. **MultiGet to batch the reference lookups against the existing index.** Does not apply: the
   off-heap index is bean's own `LsmSortedStore`/`SortedRun` (`OffHeapIndex.java:41-43`), **not**
   RocksDB — `RocksDbIndex` is a *separate* backend the export does not use
   (`CntDexExportMain` opens `OffHeapIndex.openExisting`, not `RocksDbIndex`). MultiGet cannot batch
   into bean's LSM. Even if the index *were* RocksDB, MultiGet reduces per-call overhead and
   parallelises — but the disk is **already saturated** (97 % util) by the 8-thread parallel path
   (`CntAssetMetadataSnapshotProjection.java:196-224`); the wall is total random **bytes** over
   487 GB, which MultiGet does not shrink.
2. **The side-index itself as a RocksDB column family.** Legitimate (RocksDB is already a dep for
   `RocksDbIndex`; ordered iteration, MultiGet, compaction, persistence for free). But rejected:
   (a) the repo has a **purpose-built** bounded-heap fold-spill pattern for exactly this
   (`OnDiskCip25Records` + `LsmSortedStore`, ADR-0030) — reuse-existing-components; (b) the side-index
   is **small and transient** (scoped to one export run) so RocksDB's persistence/robustness buys
   little; (c) known RocksDB risks in this codebase — the projection-persistence gap
   ([[bean-index-projection-gap]]) and `librocksdbjni` SIGSEGV under concurrency
   ([[rocksdb-perf-work-overlap]]) — argue against widening RocksDB's footprint. **Use
   `LsmSortedStore` for the spill.** RocksDB only becomes attractive if the map turns out large *and*
   we want ordered range scans + robust spill — not the case at the sizes in §6.

---

## 8. Recommendation

1. **Build the CIP-68 reference-NFT side-index during the export fold** and resolve CIP-68 from it —
   the primary fix. In-memory, reduced-record, min-refKey tie-break; **spill to `LsmSortedStore`**
   (the `OnDiskCip25Records` pattern) only if a heap budget is exceeded. This removes the 487 GB
   random reads entirely and is byte-identical (§5).
2. **Do not introduce RocksDB** for this; reuse `LsmSortedStore`.
3. **Keep the sort-merge alternative as the fallback + equivalence oracle** — run both once and diff
   rows for a definitive byte-identical proof, then rely on the side-index for repeat exports.
4. **Confirm the reference-NFT count first** (one `positiveSupplyAssets` label-100 scan) so we choose
   in-memory vs spill on data, not guesswork.

Definition of done: red→green equivalence test vs `emitFromOffHeap` over the extended corpus
(§5.3), the fold hook + tracker, the resolver wiring, `lode/` updated, `make verify-rules` green.
