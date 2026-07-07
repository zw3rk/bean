---
type: Plan
title: "CntDexExport --token-metadata CIP-68 side-index — implementation plan"
date: 2026-07-07
---

# CntDexExport `--token-metadata` CIP-68 side-index — implementation plan

Implements the design in [cntdex-emit-side-index-prd.md](cntdex-emit-side-index-prd.md). TDD
throughout (rule 0): every phase writes the failing test first. All paths absolute-from-repo-root
under `bean-index/`. Cited line numbers are master (`feat/cntdex-emit-fast` / `master` at the time of
writing).

> **Reuse-first.** Nothing here invents a new store or a new projection. The tracker reuses
> `BlockProjector.project` for create/spend semantics, `Cip67`/`Cip68` for labels + datum parsing,
> and — for the optional spill — the `OnDiskCip25Records` + `LsmSortedStore` pattern verbatim.

---

## Phase 0 — Measure the reference-NFT population (decide in-memory vs spill)

**Why first:** §6 of the PRD flags the count as the one open sizing unknown; measuring it is free.

- Add a throwaway diagnostic (or a `--count-cip68-references` flag on a small main, or just a unit
  probe) that opens the built off-heap index and counts
  `positiveSupplyAssets().stream().filter(a -> Cip67.labelOf(a.assetName()).orElse(-1) == 100).count()`
  (`OffHeapIndex.java:585-594`, `Cip67.java:36,89-106`). Also sample the inline-datum size
  distribution for those references (mean/95p) to firm up §6.2.
- **Output:** the exact reference count + datum-size profile → pick in-memory (default) vs
  spill-by-default. Record in the PRD §6.1.

_No production code lands here; it is a measurement gate._

---

## Phase 1 — `Cip68ReferenceSource` interface + the exact in-memory tracker (unit-tested in isolation)

### 1a. Interface

New file `bean-index/src/main/java/com/zw3rk/bean/index/cnt/Cip68ReferenceSource.java`:

```java
@FunctionalInterface
public interface Cip68ReferenceSource {
  /** The current CIP-68 Resolved for a user token, from the fold-built reference map (no index I/O). */
  Optional<Cip68.Resolved> resolve(AssetId userToken);
}
```

### 1b. Tracker

New file `bean-index/src/main/java/com/zw3rk/bean/index/Cip68ReferenceTracker.java`
implementing `Cip68ReferenceSource`:

- State: `Map<ByteArrayKey /*refKey*/, RefEntry> tracked` +
  `Map<ByteArrayKey /*assetKey*/, TreeMap<ByteArrayKey /*refKey, unsigned*/, Cip68.Resolved>> liveByAsset`.
  Reuse an unsigned-comparable `ByteArrayKey` (the private one in `OffHeapIndex.java:697-707` — lift
  it to a small package-visible helper, or a `Comparator<byte[]>` = `Arrays::compareUnsigned`).
- `void apply(IngestBlock block)`: iterate `BlockProjector.project(block)`
  (`BlockProjector.java:40-52`) and `switch`:
  - `case IndexMutation.CreateOutput m ->` for `match = m.match()`, if
    `match.datum().kind() == INLINE`, `parseDatum(match.datum().inline())` present, and for each
    `asset` in `match.assets().quantities().keySet()` with `Cip67.labelOf(asset.assetName()) == 100`:
    put `Resolved(md, match.createdAt().slot(), match.ref().txId(), match.ref().index())`
    (`Cip68.java:40-58`) into both maps keyed by `refKey(match.ref())` and `assetKey(asset)`.
  - `case IndexMutation.SpendOutput m ->` `remove(refKey(m.ref()))` from both maps if present.
  - `default -> {}` (ignore PutTx/PutDatum/ApplyMint/…).
- `Optional<Cip68.Resolved> resolve(AssetId userToken)`: `reference = Cip68.referenceAsset(userToken)`
  (guard the `IllegalArgumentException` for unlabelled names as `Cip68.java:127-132` does);
  `TreeMap t = liveByAsset.get(assetKey(reference))`; return `t == null ? empty : of(t.firstEntry().getValue())`.

> **Faithfulness choice.** Parse-once at create (store `Resolved`) per PRD §4.3/§6.2. If the Phase-0
> datum profile argues for storing raw bytes instead, store `byte[] inline` + provenance and call
> `Cip68.parseDatum` in `resolve` — the equivalence test (Phase 5) covers either.

### 1c. Tests (write first, red→green)

`bean-index/src/test/java/com/zw3rk/bean/index/Cip68ReferenceTrackerTest.java`:

- **Positive:** a create carrying a label-100 inline-datum NFT → `resolve(userToken)` returns the
  parsed metadata + provenance; matches `Cip68.resolveWithProvenance` against an `OffHeapIndex` fed
  the same block.
- **Move/update:** create ref@utxoA (datum v1); later spend utxoA + create ref@utxoB (datum v2) →
  `resolve` returns v2 (utxoB provenance). Burn/spend-to-nothing → `resolve` empty.
- **Negative:** non-inline datum, unparseable inline datum, non-label-100 asset name, unlabelled user
  token → `resolve` empty; never throws.
- **Adversarial tie-break:** two simultaneous live UTxOs holding the same reference NFT with distinct
  datums → `resolve` returns the **min-refKey** one, byte-equal to
  `Cip68.resolveWithProvenance(offHeapIndex, user)` (proves §5.1).

---

## Phase 2 — Wire the tracker into the export fold

Edit `bean-index/src/main/java/com/zw3rk/bean/index/CntDexExportMain.java`:

- Construct `Cip68ReferenceTracker refTracker` when `wantMetadata && offHeapIndex != null`
  (alongside the `OnDiskCip25Records assetMetadata` at `:101-105`).
- Add `if (refTracker != null) refTracker.apply(block);` to the per-block consumer (`:182-190`).
- Thread `refTracker` into the metadata emit call (`writeMetadataRowsFromOffHeap`, `:685-696`).

**Test:** extend `CntDexExportMainTest` — a small ImmutableDb fixture with a CIP-68 reference NFT;
assert the emitted `cnt_asset_metadata` row for the user token carries `name_source=cip68` and the
reference provenance, and that it equals the row from the current (matchesByAsset) path.

---

## Phase 3 — Resolver + projection consume the side-index

### 3a. `TokenMetadataResolver`

Edit `bean-index/src/main/java/com/zw3rk/bean/index/cnt/TokenMetadataResolver.java`:

- Add an optional `Cip68ReferenceSource cip68Source` field + a constructor overload (mirror the
  existing `cip68ReferencePresent` injection at `:60-69`).
- In `resolve` (`:75-78`): when `cip68Source != null`, use
  `cip25.isPresent() ? empty : cip68Source.resolve(id)` **instead of**
  `Cip68.resolveWithProvenance(index, id, gate)`. Everything else (`:79-155`) is untouched — same
  `Resolved` fields, same merge, same provenance tags.

**Test:** extend `TokenMetadataResolverTest` — with a stub `Cip68ReferenceSource`, assert `resolve`
never calls `index.matchesByAsset` (spy/throwing index) and produces the same `TokenMetadata` as the
index-backed path.

### 3b. `CntAssetMetadataSnapshotProjection`

Edit `bean-index/src/main/java/com/zw3rk/bean/index/CntAssetMetadataSnapshotProjection.java`:

- Add an `emitFromOffHeap(... , Cip68ReferenceSource refSource, ...)` overload (or extend
  `emitFromOffHeap` at `:89-99`) that builds the resolver with `refSource` instead of the
  `referenceNftGate` predicate (`:150-159`, `:186-194`).
- Keep `index.positiveSupplyAssets()` for enumeration (`:156`, `OffHeapIndex.java:585-594`) — the only
  remaining off-heap access, and it is sequential.
- The parallel in-order emit machinery (`:196-224`) is unchanged and still correct (the resolver is
  now RAM-only, so parallelism buys less, but it does no harm; consider defaulting threads=1 for the
  side-index path since there is no disk latency to hide — a tuning note, not a correctness issue).

---

## Phase 4 — Optional on-disk spill fallback (only if Phase 0 says the map is large)

New file `bean-index/src/main/java/com/zw3rk/bean/index/OnDiskCip68References.java`, modelled on
`OnDiskCip25Records.java` (`:56-120`) — a **filtered sub-index** (small, reference-NFT-only):

- Three `LsmSortedStore`s created via `LsmSortedStore.create(...)` (`:77-82`, budgets/bloom as
  `OnDiskCip25Records.java:58-61`): `refMatches` (`refKey → {slot, inline|reduced}`, KeepFirst),
  `refSpentAt` (`refKey → 1`, KeepFirst), `refByAsset` (`assetKey → refKey*`, KeepAll).
- `apply(block)`: on label-100 inline create → `refMatches.put` + `refByAsset.add`; on spend → **only
  if a small in-memory `Set<ByteArrayKey>` of tracked refKeys contains it** (keeps `refSpentAt`
  small — the same "don't record spends for untracked outputs" discipline, but gated by a tiny
  in-heap set instead of a 487 GB probe) → `refSpentAt.put`.
- `seal()` → `compact()` each store (`OnDiskCip25Records.java:101-104`).
- `resolve(userToken)`: `refByAsset.getAll(assetKey(reference))` (sorted refKeys —
  `LsmSortedStore.java:166-173`), first whose `refMatches.get` present and `refSpentAt.get` absent →
  parse/return. Byte-identical to `matchesByAsset` by construction (same stores, same order, filtered
  to references).
- `close()` deletes the scratch dir (`OnDiskCip25Records.java:113-120`).

Selection: `CntDexExportMain` picks in-memory `Cip68ReferenceTracker` by default and
`OnDiskCip68References` when a `--cnt-cip68-work-dir` / heap-budget threshold is set (mirror
`metadataWorkDir` at `:671-683`). Both implement `Cip68ReferenceSource`, so Phase 3 is unaffected.

**Test:** `Cip68ReferenceSpillEquivalenceTest` modelled on `CntAssetMetadataSpillEquivalenceTest`
(`bean-index/src/test/java/com/zw3rk/bean/index/CntAssetMetadataSpillEquivalenceTest.java`) —
the spill and the in-memory tracker resolve identically over the same corpus.

---

## Phase 5 — End-to-end equivalence gate (the byte-identical proof)

New file
`bean-index/src/test/java/com/zw3rk/bean/index/CntAssetMetadataSideIndexEquivalenceTest.java`,
modelled on `CntAssetMetadataFastEmitEquivalenceTest.java` (`:56-175`):

- Build `OffHeapIndex` + `OnDiskCip25Records` + `Cip68ReferenceTracker` from one block corpus.
- **Reference** = current `emitFromOffHeap` (matchesByAsset path). **Candidate** = the side-index
  emit. Assert `lines(reference).equals(lines(candidate))`.
- Corpus covers every source class from the existing test **plus** the CIP-68 lifecycle cases the
  existing test omits (PRD §5.3): reference **moved/updated** (spend+recreate), reference
  **burned/spent** (fall through to CIP-26), **unparseable** inline datum (skipped), and the
  **two-simultaneous-live-UTxO** adversarial tie-break (min-refKey wins in both).
- Assert the candidate path issues **no** `matchesByAsset` call (wrap the `OffHeapIndex` so
  `matchesByAsset` throws, proving the 487 GB store is untouched for CIP-68).

This is the CI-able synthetic-ground-truth gate (CLAUDE "synthetic ground truth — don't default to an
external oracle"): correctness is a local assertion, not a mainnet diff.

---

## Phase 6 — Regression + docs + verify

- Regression test (rule 9) for any bug found while implementing, under
  `bean-index/src/test/java/com/zw3rk/bean/index/regression/Regression_<issue>_<slug>.java`,
  failing-test commit before the fix.
- Update `lode/decisions/0028-dex-cnt-analytics-architecture.md` (or add a short ADR) noting the
  CIP-68 side-index as the emit-time CIP-68 resolution path; link this plan + the PRD. Update the
  CNT/DEX handoff (`lode/handoff/2026-07-02-cnt-dex.md`) landing state if this ships.
- `nix develop -c gradle :bean-index:test` scoped to the new + touched tests, then
  `nix develop -c make verify-rules`.
- Commit per concern: (1) interface + tracker + unit tests, (2) fold wiring, (3) resolver/projection
  wiring, (4) equivalence gate, (5) optional spill, (6) docs.

---

## Files touched (summary)

| File | Change |
|---|---|
| `.../index/cnt/Cip68ReferenceSource.java` | **new** — interface |
| `.../index/Cip68ReferenceTracker.java` | **new** — in-memory tracker |
| `.../index/OnDiskCip68References.java` | **new (optional)** — spill fallback |
| `.../index/CntDexExportMain.java` | build tracker; `refTracker.apply(block)` in the fold; thread into emit (`:101-105,182-190,685-696`) |
| `.../index/cnt/TokenMetadataResolver.java` | optional `Cip68ReferenceSource`; use it instead of `matchesByAsset` (`:60-78`) |
| `.../index/CntAssetMetadataSnapshotProjection.java` | `emitFromOffHeap` overload builds resolver with the side-index (`:89-99,150-159`) |
| tests | tracker unit, resolver, spill equivalence, end-to-end side-index equivalence, regression |

## Risks / watch-items

- **Sizing** (Phase 0 resolves): if references are at the 10^6+ end with fat datums, default to spill.
- **Tie-break fidelity**: covered by the adversarial two-live-UTxO test (§5.1); must match OffHeap
  `refKey` order, not InMemory `MATCH_ORDER` (`InMemoryIndex.java:777-778`).
- **Tip-skew**: run the export fold over the same ImmutableDb the off-heap index was built to (PRD
  §5.4) — same accepted skew as the CIP-25 spill.
- **`--cnt-only` path**: no fold runs, so no side-index; the existing gated `matchesByAsset` remains
  the fallback there (leave it wired).
