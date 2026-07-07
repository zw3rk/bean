---
type: Plan
title: "CntDexExport --token-metadata sort-merge emit — implementation plan"
date: 2026-07-07
---

# CntDexExport `--token-metadata` sort-merge emit — implementation plan

Companion to the PRD: [`cntdex-emit-sort-merge-prd.md`](cntdex-emit-sort-merge-prd.md).
Replace the per-asset random CIP-68 point-join in the metadata emit with a single
sort-ordered (sort-merge) pass. **Byte-identical output is the gate.** TDD throughout
(rule 0): every phase writes the failing test first.

Citations are to **master @ `6a93e2c5b`**. All new code lives in `bean-index`; **no
`storage` change is required** (the ordered/merge primitives already exist — PRD §4).

Base directory: `bean-index/src/main/java/com/zw3rk/bean/index/`.

---

## Implementation status — landed on `feat/cntdex-emit-sortmerge`

Phases 0-3 are implemented and green (Phase 4's CntDexExport wiring is satisfied by routing
`emitFromOffHeap` through the default; the optional run-count log and the Phase-5 spill are
deferred as scale/diagnostic residue, and Phase-6 live validation stays the non-synthesizable
residue). **One correctness-critical deviation from Phase 1's suggested primitive:**

- **Level A uses `byAsset.forEachValue(assetKey, …)` per reference key in sorted order — NOT
  `forEachValueBySortedKeys`.** `LsmSortedStore.forEachValueBySortedKeys` /
  `SortedRun.forEachValueBySortedKeys` emit **one value per key** (they are written for *unique-key*
  side tables such as `matches`, per their Javadoc), so on the **multimap** `byAsset` they would
  return only the smallest `refKey` per reference NFT and silently drop every reference held by
  more than one UTxO — exactly the adversarial two-holder case the corpus now pins. `forEachValue`
  streams **all** holders, and iterating the reference keys in ascending `assetKey` order keeps the
  access monotonic. The random-access wall the PRD targets is **Level B** (hash-keyed `refKey`
  point reads into the 487 GB `matches`/`spentAt`); that is what becomes one sequential
  `forEachMatchBySortedRefKeys` sweep, and `byAsset` reads were already near-sequential.
- **The accept test includes datum parseability.** `OffHeapIndex.forEachCip68ReferenceMatch` takes
  a caller `Predicate<Match>` and keeps the first Match per reference for which it holds; the
  projection passes `m -> Cip68.resolvedFrom(m).isPresent()` (unspent + INLINE + parseable). Both
  the point path and the sort-merge path funnel their winner selection through the shared
  `Cip68.resolvedFrom`, so a datum that is INLINE-but-unparseable is skipped identically (a
  "first-unspent-inline" test alone would diverge on the two-holder case).
- **TokenMetadataResolver uses a named factory, not an overloaded constructor.** Two 4-arg
  constructors differing only by functional-interface type (`Predicate` vs `Function`) are
  ambiguous for lambda arguments, so the precomputed-table variant is
  `TokenMetadataResolver.withReferenceResolver(assetMetadata, offChain, cip68Resolver)`.

---

## Guiding invariants (do not break)

- Output = the same rows in the same **ascending `assetKey` scan order** as
  `emitParallelOrdered` (`CntAssetMetadataSnapshotProjection.java:196-224`).
- CIP-25 precedence, "first-unspent-inline-datum wins" in ascending `refKey` order, and the
  reference-NFT gate semantics are preserved verbatim (PRD §5).
- No fold change, no schema change, no `storage` change. Reuse
  `LsmSortedStore.forEachValueBySortedKeys` (`storage/…/LsmSortedStore.java:204-222`) and
  `OffHeapIndex.forEachMatchBySortedRefKeys` (`OffHeapIndex.java:400-414`).

---

## Phase 0 — Characterisation test / baseline (red first)

**Goal:** lock the current behaviour as the oracle before touching the emit.

- **Test (new):** `CntAssetMetadataSortMergeEquivalenceTest` (mirror the corpus of
  `CntAssetMetadataFastEmitEquivalenceTest`, which already asserts `emitFromOffHeap ≡
  emitFromQueryIndex`). Assert the *not-yet-existing* sort-merge emitter equals
  `emitFromQueryIndex` byte-for-byte. It fails to compile → the red state that authorises
  the code.
- **Corpus additions** (adversarial, per PRD §6): (a) a reference asset held by **two**
  live UTxOs where only the higher-`refKey` UTxO carries a parseable inline datum
  (locks "first-wins" order); (b) a reference NFT whose only live UTxO is **spent**
  (must resolve empty); (c) two user tokens (222 + 333) sharing one reference NFT (one
  join entry feeds two output rows).
- **Files:** `bean-index/src/test/java/com/zw3rk/bean/index/CntAssetMetadataSortMergeEquivalenceTest.java`.

---

## Phase 1 — `OffHeapIndex`: batched ordered CIP-68 reference resolver

**Goal:** one method that, given the sorted set of needed reference assets, returns their
current inline-datum matches via a two-level sort-merge — composing primitives that already
exist.

- **New method (package-scoped for the projection, or public):**
  ```java
  // Ordered CIP-68 reference join: for each reference AssetId in `sortedReferenceAssets`
  // (ascending assetKey order), invoke `sink` with the FIRST unspent, INLINE-datum Match
  // in ascending refKey order — the same Match matchesByAsset()/Cip68 would select — using
  // a single monotonic pass over byAsset, then matches ⋈ spentAt. No random point reads.
  void forEachCip68ReferenceMatch(List<AssetId> sortedReferenceAssets,
                                  BiConsumer<AssetId, Match> firstUnspentInline)
  ```
- **Implementation (reuse, do not reinvent — see project memory `reuse-existing-components`):**
  1. **Level A:** map `assetKey` over `sortedReferenceAssets`; call
     `byAsset.forEachValueBySortedKeys(sortedAssetKeys, (assetKey, refKeyBytes) -> …)`
     (`LsmSortedStore.java:204-222`). Build `refKey → referenceAssetKey` (a
     `TreeMap`/`byte[]` keyed map) and the ascending `refKey` list. `byAsset` is an existing
     field (`OffHeapIndex.java:167`).
  2. **Level B:** feed the sorted `refKey`s to the existing
     `forEachMatchBySortedRefKeys(Iterable<byte[]> refKeys, Consumer<Match>)`
     (`OffHeapIndex.java:400-414`; callers pass a `TreeSet<byte[]>(Arrays::compareUnsigned)`
     — see `forEachMatchByAssetPrefix`, `OffHeapIndex.java:385-388`) — it already joins
     `matches ⋈ spentAt` in one ordered pass and yields fully-formed `Match`es (with spend). For each `Match`, recover its
     `refKey` via `IndexCodecs.refKey(match.ref())` (`IndexCodecs.java:34-47`), look up the
     `referenceAssetKey`, and keep the **first** `Match` per reference asset that satisfies
     `isUnspent() && datum().kind()==INLINE` (mirror `cnt/Cip68.java:138-146`). Because Level
     B visits refKeys ascending, "first seen that qualifies" = matchesByAsset's first-wins.
  3. Invoke `firstUnspentInline.accept(referenceAsset, match)` once per resolved reference.
- **Optional Level-B skip variant (see PRD §6 risk):** add an overload that uses a
  binary-search-skip pass over `matches`/`spentAt` (à la `SortedRun.forEachValueBySortedKeys`,
  `SortedRun.java:288-303`) instead of the full `forEachEntryBySortedKeys` scan
  (`OffHeapIndex.java:416-444`), for sparse reference sets. Ship the full-scan variant first;
  add the skip variant behind a density heuristic if profiling warrants.
- **Tests:** `OffHeapIndexTest` additions (there is an existing
  `bean-index/src/test/java/com/zw3rk/bean/index/OffHeapIndexTest.java`):
  - positive: N reference assets each with one live inline-datum UTxO → all resolved,
    provenance (`createdAt().slot()`, `ref().txId()`, `ref().index()`) correct.
  - first-wins: two UTxOs, both inline-datum, unspent → the ascending-`refKey` one is
    returned; matches `matchesByAsset(reference)` on the same fixture.
  - spent: only live UTxO spent → not resolved.
  - absent reference / not-labelled / burned → not resolved.
- **Files:** `OffHeapIndex.java` (+ `IndexCodecs.refKey` may need package visibility — it is
  already package-static, `IndexCodecs.java:34`).

---

## Phase 2 — `Cip68`: resolve from a precomputed reference table

**Goal:** a resolve variant that consults the Phase-1 result table instead of the index, so
Stage 4 can re-run the *identical* resolver in output order without any disk read.

- **New method:**
  ```java
  // As resolveWithProvenance, but reads the current reference-NFT metadata from a
  // precomputed map (referenceAsset -> Resolved) built by a batched sort-merge, instead of
  // index.matchesByAsset. Byte-identical to resolveWithProvenance for the same reference set.
  static Optional<Resolved> resolveFromPrecomputed(
      AssetId userToken, Map<AssetId, Resolved> byReferenceAsset)
  ```
  Derive `referenceAsset(userToken)` (`cnt/Cip68.java:67-69`), return
  `Optional.ofNullable(byReferenceAsset.get(reference))`. Reuse `parseDatum`/`Resolved`
  unchanged (`cnt/Cip68.java:41-101`).
- **`TokenMetadataResolver`:** add a constructor / factory that takes a
  `Function<AssetId, Optional<Cip68.Resolved>>` (default = `id -> Cip68.resolveWithProvenance(
  index, id, gate)`, sort-merge = `id -> Cip68.resolveFromPrecomputed(id, table)`), so
  `resolve` (`cnt/TokenMetadataResolver.java:71-79`) is otherwise **untouched** — the merge
  policy, precedence, and output shape stay identical. Keep the existing gated constructor
  (`cnt/TokenMetadataResolver.java:60-69`) working.
- **Tests:** `cnt/Cip68Test` — `resolveFromPrecomputed` equals `resolveWithProvenance` on a
  shared fixture (present, absent, multi-user-token-one-reference). Files:
  `bean-index/src/test/java/com/zw3rk/bean/index/cnt/Cip68Test.java`.

---

## Phase 3 — `CntAssetMetadataSnapshotProjection`: the sort-merge emit path

**Goal:** wire Stages 1-4 into a new emitter alongside `emitRowsFast`.

- **New static method** `emitRowsSortMerge(network, OffHeapIndex, Cip25RecordSource,
  OffChainTokenMetadataSource, ProjectionSink)`:
  1. `List<AssetId> assets = index.positiveSupplyAssets();` (`OffHeapIndex.java:585-594`) —
     one scan, ascending key order (reused for Stages 1 and 4).
  2. **Stage 1:** build the distinct needed-reference set: for each `asset`, if
     `Cip67.labelOf(asset.assetName())` is a user-token label (222/333/444,
     `cnt/Cip67.java:36-42,89-106`) **and** `assetMetadata.cip25Record(asset).isEmpty()`
     (precedence, `cnt/TokenMetadataResolver.java:75-79`), add `Cip68.referenceAsset(asset)`.
     Intersect with the existing `referenceNftGate` present-set
     (`CntAssetMetadataSnapshotProjection.java:186-194`) so only minted references survive.
  3. **Stage 2:** sort the reference set (or spill — Phase 5).
  4. **Stage 3:** `index.forEachCip68ReferenceMatch(sorted, (ref, match) -> table.put(ref,
     toResolved(match)))` → `Map<AssetId, Cip68.Resolved> table`.
  5. **Stage 4:** `TokenMetadataResolver resolver = new TokenMetadataResolver(index,
     assetMetadata, offChain, id -> Cip68.resolveFromPrecomputed(id, table));` then iterate
     `assets` in order and `emit(sink, resolveRow(network, asset, resolver))` — reusing the
     existing `emit`/`resolveRow` helpers (`CntAssetMetadataSnapshotProjection.java:226-237`).
- **Selection:** route `emitFromOffHeap`
  (`CntAssetMetadataSnapshotProjection.java:89-99`) to `emitRowsSortMerge`, keeping
  `emitRowsFast` (the parallel path) available behind a system property
  (`bean.index.cnt.metadata.emit.mode = sort-merge | parallel`), defaulting to `sort-merge`.
  The parallel path stays as a fallback + differential oracle.
- **Tests:** the Phase-0 `CntAssetMetadataSortMergeEquivalenceTest` now compiles and must go
  green (`emitRowsSortMerge ≡ emitFromQueryIndex ≡ emitFromOffHeap`). Add a golden check
  against `ProjectionPublicMetadataGoldenTest` (exists on master) so the public row bytes are
  pinned.

---

## Phase 4 — `CntDexExportMain` wiring + ordering guard

- No behavioural change needed if Phase 3 routes through `emitFromOffHeap` (called at
  `CntDexExportMain.java:685-696`). Confirm `assetMetadata.seal()`
  (`CntDexExportMain.java:202-204`) still precedes the emit (Stage 1 needs the compacted
  CIP-25 store).
- **Compaction expectation:** document that the export runs on a compacted index (the fold's
  `OffHeapIndex.compact()`, `OffHeapIndex.java:197-202`); the merge is correct on N runs but
  is fastest at 1 run/store. `openExisting` does **not** auto-compact
  (`OffHeapIndex.java:152-154`) — add a startup log of `byAsset`/`matches` run counts so an
  un-compacted store is visible in the export summary (`CntDexExportMain.java:206-231`).
- **Tests:** `CntDexExportMainTest` (exists) — a small end-to-end from-genesis fixture with a
  CIP-68 asset, run with `--token-metadata`, assert the emitted `cnt_asset_metadata` file is
  identical under `emit.mode=sort-merge` vs `parallel`.

---

## Phase 5 — Spill guard for the reference-key sort + resolved table (scale)

Only if the in-heap reference set / resolved table is too large at mainnet scale (PRD §4;
unlikely — sub-GB expected). Mirror `OnDiskCip25Records` (an `LsmSortedStore`-backed,
sealed-before-read spill keyed by `assetKey`):

- Spill the distinct reference `assetKey`s to a temp `SortedRun` (already produced in sorted
  order by the store's merge), or spill the `referenceAssetKey → Resolved` table to an
  `LsmSortedStore`. Stage 4 point-reads it in ascending order — itself sequential because
  Stage 4 scans assets in key order.
- Reuse the export's `--cnt-metadata-work-dir` scratch convention
  (`CntDexExportMain.java:671-683`).
- **Tests:** a spill-equivalence test in the shape of the existing
  `CntAssetMetadataSpillEquivalenceTest` (on master) — force a tiny spill threshold, assert
  identical output.

---

## Phase 6 — Live/scale validation (synthesize first, per CLAUDE.md)

- **Synthetic scale test:** a generated index with a few hundred K assets incl. a realistic
  CIP-68 fraction; assert `emitRowsSortMerge ≡ emitRowsFast` byte-for-byte and record the
  access pattern (monotonic vs random) — no external oracle needed.
- **Live check (residue only):** run the real from-genesis mainnet export at
  `/srv/bean-index/fg/mainnet-lsm-idx` with `emit.mode=sort-merge`; confirm (a) `sdb` shows
  **sequential** read pattern (large avgrq-sz, readahead hits) not 97 %-util random thrash,
  (b) throughput ≫ 1 MB/min, (c) the emitted rows diff-clean against a `parallel`-mode run on
  the same store. This is the only step that needs the real 487 GB store; everything above is
  offline/CI-able.

---

## Touch list (summary)

| File | Change | Tests |
|---|---|---|
| `OffHeapIndex.java` | + `forEachCip68ReferenceMatch` (Level A `forEachValueBySortedKeys` + Level B `forEachMatchBySortedRefKeys`); optional skip variant | `OffHeapIndexTest` |
| `cnt/Cip68.java` | + `resolveFromPrecomputed(userToken, table)` | `cnt/Cip68Test` |
| `cnt/TokenMetadataResolver.java` | + ctor taking a `Function<AssetId,Optional<Resolved>>` reference resolver; `resolve` body unchanged | `cnt/…` |
| `CntAssetMetadataSnapshotProjection.java` | + `emitRowsSortMerge`; route `emitFromOffHeap`; mode property | `CntAssetMetadataSortMergeEquivalenceTest`, golden |
| `CntDexExportMain.java` | run-count log; confirm seal ordering | `CntDexExportMainTest` |
| (opt) spill | reuse `OnDiskCip25Records`/`LsmSortedStore` pattern | spill-equivalence |
| `storage/*` | **none** | — |

## Definition of done

- `emitRowsSortMerge ≡ emitFromQueryIndex ≡ emitFromOffHeap` byte-for-byte over the extended
  adversarial corpus (incl. two-UTxO first-wins, spent-only, shared-reference).
- Golden `cnt_asset_metadata` rows unchanged.
- Live mainnet export shows sequential disk + ≫1 MB/min; diff-clean vs parallel mode.
- Apache-2.0 headers; no banned trailers; `lode/` updated; `make verify-rules` green.
