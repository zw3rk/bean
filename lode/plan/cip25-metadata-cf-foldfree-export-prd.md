---
type: PRD
title: "Fold-free CNT export — CIP-25 mint metadata as an incrementally-maintained RocksDB CF"
date: 2026-07-07
---

<!--
Copyright 2026 zw3rk pte. ltd.
Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
Apache-2.0.
-->

# Fold-free CNT export — CIP-25 mint metadata as a maintained RocksDB CF — PRD

**Status:** Implemented on `feat/cip25-metadata-cf` (schema v6, `Cf.ASSET_CIP25` +
`Cip25RecordCodec` shared codec + `RocksDbReadView implements Cip25RecordSource` + fold-free export
wiring + `Cip25BackfillMain`). Byte-identical gate (`Cip25CfVsFoldEquivalenceTest`), re-mint-rollback
regression (`Regression_96_cip25_cf_stale_after_remint_rollback`), and jqwik
equivalence-after-rollback (`RocksDbRollbackProperties`) green. Not deployed.
**Companion:** [cip25-metadata-cf-foldfree-export-plan.md](cip25-metadata-cf-foldfree-export-plan.md)
(phased implementation + tests).
**Related:** [ADR-0039](../decisions/0039-rocksdb-primary-index-backend.md) (RocksDB is the primary
index; the LSM is the fallback), [cntdex-export-rocksdb-primary-prd.md](cntdex-export-rocksdb-primary-prd.md)
(the read-mode + projection-read design this extends), [ADR-0030](../decisions/0030-analytics-index-lsm.md)
(the LSM the export fold currently rides on), [cntdex-emit-sort-merge-prd.md](cntdex-emit-sort-merge-prd.md)
(the sibling "make the emit sequential, not random" pattern).

---

## 1. Problem

The RocksDB-primary CNT export is **fast on the emit** — it renders one `cnt_asset` row per
positive-supply asset straight from the maintained `ASSET_SUPPLY` / `ASSET_FIRST_MINT` /
`ASSET_HOLDER_COUNT` projection CFs, never re-scanning the 46 GB `matches`/`byAsset` data and never a
sort-merge (`CntDexExportMain.writeCntRowsFromRocksDb`,
`bean-index/.../CntDexExportMain.java:716-737`; `RocksDbReadView.forEachPositiveAsset`,
`bean-index/.../RocksDbReadView.java:472-503`).

But the **CIP-25 token-metadata half of the same export still folds the whole settled ImmutableDB.**
Even with `--rocksdb-index` set (`rocksView != null`), a `--token-metadata` run:

1. sets `wantMetadata = tokenMetadata && !cntOnly && !sundaeFastBackfill`
   (`CntDexExportMain.java:134`), which forces the run down the **non-`cntOnly`** branch;
2. opens the ImmutableDB — `try (ImmutableDb db = new ImmutableDb(immutableDb); …)`
   (`CntDexExportMain.java:191`);
3. **folds every settled block** through `runDexBackfill(db, block -> { … if (assetMetadata != null)
   { assetMetadata.apply(block); } … })` (`CntDexExportMain.java:220-232`, esp. `227-229`); each
   `assetMetadata.apply(block)` is `AssetMetadataProjection.forEachMintedCip25(block, sink)`
   (`OnDiskCip25Records.java:96-99`) — the CIP-25 fold;
4. `assetMetadata.seal()` compacts the spill (`CntDexExportMain.java:244-245`);
5. the emit reads CIP-25 from that freshly-folded `assetMetadata` (an `OnDiskCip25Records`), **not**
   from `rocksView`: `writeMetadataRows(network, rocksView, assetMetadata, cip26, projectionSink)`
   (`CntDexExportMain.java:255-258`).

**Root cause.** RocksDB has *no* CIP-25 column family. The only mint-related CF, `MINT_HISTORY`
(`Cf.MINT_HISTORY`, `RocksDbIndex.java:146`), stores per-event `MintEvent(slot, txId, qty)` only
(`applyMint` → `ctx.put(Cf.MINT_HISTORY, mintHistoryKey(...), encodeMintEvent(new MintEvent(slot,
txId, qty)))`, `RocksDbIndex.java:724-727`; codec `IndexCodecs.encodeMintEvent`,
`IndexCodecs.java:151-161`) — **the label-721 metadata is never persisted**. So the only way to get
CIP-25 out of a settled export is to re-parse the auxiliary data by re-folding the ImmutableDB.

**Operational cost (verified).** That fold is the heap/CPU/time cost that swap-thrashed `idx`: a full
RocksDB CNT export took ~2h+ and pinned swap alongside the three live producers. `OnDiskCip25Records`
already spills the fold off-heap to bounded memtable + runs to *survive* the fold
(`OnDiskCip25Records.java:32-55`), but bounded heap does not make the fold **cheap** — it still
decodes every block's CBOR, re-parses every aux blob, and reads the whole ImmutableDB off a
contended disk.

**The payoff we want:** a *light* CNT export that reads CIP-25 from a maintained CF, opens **no**
ImmutableDB for the metadata path, and therefore runs on `idx` without swap.

---

## 2. Verified evidence (source anchors, read on `master` @ `30c413c97`)

| Claim | Anchor |
|---|---|
| Emit is fast (precomputed projections) | `CntDexExportMain.java:716-737`, `RocksDbReadView.java:472-503` |
| Metadata path still opens ImmutableDB under `--rocksdb-index` | `CntDexExportMain.java:134`, `:191`, `:220-232` |
| The fold = `AssetMetadataProjection.forEachMintedCip25` | `OnDiskCip25Records.java:96-99`, `AssetMetadataProjection.java:129-153` |
| Emit reads CIP-25 from `assetMetadata`, not `rocksView` | `CntDexExportMain.java:255-258`, `:774-782` |
| `MINT_HISTORY` stores only `MintEvent(slot,txId,qty)` — no metadata | `RocksDbIndex.java:724-727`, `IndexCodecs.java:151-171` |
| `apply(IngestBlock)` / `applySettled(IngestBlock)` receive the full block | `RocksDbIndex.java:508`, `:565` |
| `IngestBlock` carries `List<BlockTransaction>`, each with `byte[] auxBytes` | `IngestBlock.java:33-48`, `ConwayBlockBody.java:37-42` |
| Generic journal: `ctx.put` records `UndoOp(cf,key,prevValue)`; rollback inverts | `RocksDbIndex.java:2037-2043`, `:772-784` |
| `applySettled` runs with `undo == null` (no per-block journal) | `RocksDbIndex.java:573-575` |
| From-genesis fold drives `applySettled` / `finishSettledBackfill` | `IndexIngestor.java:75-106` |
| New CFs auto-create on open (`setCreateMissingColumnFamilies(true)`) | `RocksDbIndex.java:250-251` |
| Schema-version mismatch is rejected on open | `RocksDbIndex.java:389-391`, `RocksDbReadView.java:214-223` |
| Holder projection "ready" gate + rebuild-on-open precedent | `RocksDbReadView.java:259-276`, `RocksDbIndex.java:445-457` |
| Emit already accepts a `Cip25RecordSource` (pluggable) | `CntAssetMetadataSnapshotProjection.java:77-92`, `Cip25RecordSource.java:33-37` |
| The exact field subset the export persists/reads | `OnDiskCip25Records.java:122-210` |

### Feasibility verdicts (asked in the task)

- **Does `apply()` have the aux data? YES.** `apply(IngestBlock)` (`RocksDbIndex.java:508`) and
  `applySettled(IngestBlock)` (`:565`) both receive the whole `IngestBlock`, whose `transactions()`
  are `ConwayBlockBody.BlockTransaction`s each carrying `byte[] auxBytes`
  (`ConwayBlockBody.java:37-42`, `null` when absent). `AssetMetadataProjection.forEachMintedCip25`
  already reads exactly `btx.auxBytes()` off that structure (`AssetMetadataProjection.java:131-135`).
  We can call the identical static extractor from inside `apply`/`applySettled`.
- **Is the backfill cheap or a full re-fold?** **Both, depending on the index's provenance:**
  - **From-genesis-built index (the operational default on `idx`): FREE.** Adding the capture to
    `applySettled` means the node's existing from-genesis fold populates the CF as it goes — no extra
    pass. Every export after that is fold-free.
  - **An already-built index that is *not* re-folded from genesis: a one-time re-fold is required.**
    The metadata is unrecoverable from any existing CF (`MINT_HISTORY` has no aux), so there is no
    self-healing rebuild-on-open like `ASSET_SUPPLY`/`ASSET_HOLDER_COUNT` enjoy
    (`RocksDbIndex.java:445-505` rebuild those *from other CFs*). Backfilling this CF costs one fold
    of the settled ImmutableDB — the same cost as one export fold, but **paid once and persisted**,
    after which every export is fold-free.

### The single biggest risk

**Reorg/rollback fidelity of a brand-new incremental projection.** The CF must reproduce
`AssetMetadataProjection`'s "latest positive-mint wins / burn never updates" rule *through* volatile-window
re-mints and rollbacks — a re-mint that overwrites an asset's metadata inside the last `k` blocks and
is then rolled back must restore the *prior* metadata byte-for-byte. This is the exact class of the
just-fixed stale-`holderCount`-after-spend bug
(`Regression_leaderboard_holdercount_stale_after_spend`). It is *structurally* mitigated (the generic
`ctx.put` journal already inverts a value overwrite, §5), but it is unproven for this keyspace and is
where the whole risk lives; §6 specifies the rollback correctness design and its test battery.

---

## 3. Goals / non-goals

**Goals**
- G1. Persist per-asset CIP-25 (label-721) mint metadata in a maintained RocksDB CF, holding the
  exact field subset the export reads (§4).
- G2. Populate it incrementally on the ingest path (`apply` + `applySettled`), byte-identically to
  `AssetMetadataProjection.forEachMintedCip25`.
- G3. Roll it back correctly under reorg (latest-mint-wins survives undo; §6).
- G4. Let the CNT export read CIP-25 from the CF via `RocksDbReadView`, dropping the ImmutableDB fold
  from the metadata path; make `--immutabledb` **optional** for a CNT+metadata export.
- G5. Byte-identical `cnt_asset_metadata` rows vs the current fold-sourced path, gated in CI (§8).

**Non-goals**
- N1. **DEX export stays fold-based.** DEX trade extraction is a per-block fold
  (`dexProjection.apply(dexContext, block, projectionSink)`, `CntDexExportMain.java:230`), not a
  maintained projection; a DEX or DEX+metadata run still needs `--immutabledb` for the DEX blocks.
  "Fold-free" scopes to **CNT + token-metadata**.
- N2. **CIP-68 stays live-resolved.** CIP-68 reference-NFT metadata is mutable and is resolved from
  the index at query time (`AssetMetadataProjection.java:50-54`, `Cip68#resolve`); it is already
  served off `rocksView` today and is untouched here.
- N3. **CIP-26 off-chain registry** is unchanged (`Cip26Registry`, file-loaded).
- N4. No change to the `MINT_HISTORY` CF (per-event history is a separate concern).

---

## 4. CF design — `ASSET_CIP25`

A new column family, added to the `Cf` enum next to the other asset projections
(`RocksDbIndex.java:144-152`):

```
ASSET_CIP25("assetMetadata")
```

- **Key:** `IndexCodecs.assetKey(asset)` = `policyId(28) ‖ assetName` (`IndexCodecs.java:60-67`) —
  the *identical* key `ASSET_SUPPLY` / `ASSET_FIRST_MINT` / `ASSET_HOLDER_COUNT` use, so the emit's
  co-scan (`forEachPositiveAsset`, `RocksDbReadView.java:472-503`) can join it with a `multiGet`
  exactly like it already joins first-mint + holder-count (`:505-526`).
- **Value:** the **exact resolver-read subset** `OnDiskCip25Records` already persists
  (`OnDiskCip25Records.java:122-210`): `slot(8) ‖ block(8) ‖ [4+n] txId ‖ propertiesNonEmpty(1)` then
  `name, image, mediaType, description, ticker, url` as length-prefixed UTF-8 (`-1` == null) and
  `decimals` as length-prefixed two's-complement. This subset is what
  `TokenMetadataResolver` reads (`ticker`/`decimals`/`url` + name/image/mediaType/description +
  `properties.isEmpty()`), so a decode reconstructs a `Cip25Record` byte-identical to the fold's
  (`reconstructProperties` + the non-empty sentinel, `OnDiskCip25Records.java:212-240`).
- **Codec sharing (byte-identity by construction).** Extract that value codec into a single shared
  `Cip25RecordCodec` (or `IndexCodecs.encodeCip25Record` / `decodeCip25Record`) reused by **both**
  `OnDiskCip25Records` and the new CF, so the two encodings cannot drift. The LSM's leading 8-byte
  `sequence` tag is *vestigial* for RocksDB (RocksDB point-put is last-write-wins in fold order, so
  no max-by-sequence merge is needed); `decode()` already skips it (`OnDiskCip25Records.java:190`),
  so the CF can write a `0` (or the slot) in that slot and decode identically, or the shared codec
  can drop the tag for the CF variant. **Either way `decode` returns the identical `Cip25Record`.**

**Schema markers**
- Bump `RocksDbIndex.SCHEMA_VERSION` `5 → 6` (`RocksDbIndex.java:96`); the `Cf` enum and
  `RocksDbSchema.SCHEMA_VERSION` (`RocksDbSchema.java:42`) follow. `setCreateMissingColumnFamilies(true)`
  (`RocksDbIndex.java:251`) auto-creates the empty CF, so no manual column-family migration — the
  *data* backfill (§7) is the only real cost.
- Add a completeness marker `META_CIP25_PROJECTION_VERSION` + state (`current`/`rebuilding`) +
  tip/matchCount, mirroring the holder-projection markers (`RocksDbIndex.java:104-108`, `:483-489`).
  `RocksDbReadView.cip25ProjectionReady()` reads it (mirror of `readHolderProjectionReady`,
  `RocksDbReadView.java:259-266`) so the export can *know* whether the CF is trustworthy before it
  chooses fold-free vs fallback (§5).

**Storage cost.** ~10M assets on mainnet (`OnDiskCip25Records.java:36`); the persisted value is the
compact resolver-subset, dominated by `image`/`url` strings — order ~100–300 B/asset ⇒ roughly
**1–3 GB** added to the 46 GB store (Snappy-compressed on disk, less). Modest and one-time-linear in
asset count; it does not grow per block beyond new mints.

---

## 5. Capture (ingest) + wiring (export)

### 5.1 Capture in `apply` and `applySettled`

Inside the existing `WriteBatch` in both `apply` (`RocksDbIndex.java:519-531`) and `applySettled`
(`:573-584`), after the mutation loop and before `db.write`, run the identical extractor and journal
each write through the same `BatchContext`:

```
AssetMetadataProjection.forEachMintedCip25(
    block, (assetId, record) -> ctx.put(Cf.ASSET_CIP25, assetKey(assetId), Cip25RecordCodec.encode(record)));
```

- `forEachMintedCip25` (`AssetMetadataProjection.java:129-153`) is the *same* static method the
  oracle path uses, so capture is byte-identical: it only records assets the tx **mints with a
  positive quantity** (`btx.tx().mint().quantities()`, `:140-145`) — burns (negative qty) never write
  — and normalises v1 hex-text / v2 byte-string keys via `Cip25.toBytes` so the stored `AssetId`
  byte-matches the minted one (`Cip25.java:264-286`).
- **Use `ctx.put`, not `putIfAbsent`.** CIP-25 is *mutable* (latest-mint-wins); `ASSET_FIRST_MINT`
  uses `putIfAbsent` because first-mint is immutable (`RocksDbIndex.java:721`), but metadata must be
  overwritable. `ctx.put` overwrites and journals the prior value (§6).
- **Aux is parsed once.** `BlockProjector` may already decode aux for `PutMetadata` /
  `METADATA_BY_SLOT`; a follow-up can parse the label map once and feed both sinks. Not required for
  correctness — noted as an optimisation.

### 5.2 Serve from `RocksDbReadView`

- `RocksDbReadView implements Cip25RecordSource` with a new
  `Optional<Cip25Record> cip25Record(AssetId)` = one point-get on `Cf.ASSET_CIP25` decoded via the
  shared codec (mirror `assetSupply`, `RocksDbReadView.java:392-399`), plus
  `cip25ProjectionReady()` (mirror `holderProjectionReady`, `:259-276`).
- The emit is already source-pluggable: `CntAssetMetadataSnapshotProjection.emitFromQueryIndex(context,
  Cip25RecordSource assetMetadata, cip26, sink)` (`:77-92`) iterates the QueryIndex's minted assets
  and resolves each through the injected `Cip25RecordSource`. **Zero change** to the emit — we just
  pass `rocksView` as the `Cip25RecordSource`.

### 5.3 Export selection in `CntDexExportMain`

- When `rocksView != null && rocksView.cip25ProjectionReady()`: pass `rocksView` (not a folded
  `OnDiskCip25Records`) to `writeMetadataRows` (`CntDexExportMain.java:255-258`), and **do not** build
  `OnDiskCip25Records` or run the metadata fold.
- Lift the `wantMetadata = tokenMetadata && !cntOnly` restriction (`CntDexExportMain.java:134`) so
  `--cnt-only --token-metadata --rocksdb-index` is valid. In `--cnt-only` the ImmutableDB is never
  opened (`:143` gate) — so this is the **fold-free, `--immutabledb`-free** CNT+metadata export.
- **Graceful fallback (keep the oracle path alive).** If `cip25ProjectionReady()` is false:
  - if `--immutabledb` is present → fall back to today's behaviour (build `OnDiskCip25Records` by
    folding) — unchanged;
  - if absent → fail fast with an actionable message ("CIP-25 CF not populated; run the one-time
    backfill (§7) or pass `--immutabledb` to fold"). This mirrors the existing `holderProjectionReady`
    gate + message (`CntDexExportMain.java:718-722`).

### 5.4 What still needs `--immutabledb`?

| Export mode | Needs `--immutabledb`? |
|---|---|
| `--cnt-only` (no metadata) | No (already) — reads projection CFs |
| **`--cnt-only --token-metadata` + populated CF** | **No (new)** — CIP-25 from the CF |
| `--token-metadata` **with DEX** (not `--dex-only`, not `--cnt-only`) | Yes — DEX folds blocks |
| any `--dex …` | Yes — DEX trade extraction is a per-block fold |

So "fold-free" delivers exactly the **light CNT+metadata export** the task wants; DEX is out of scope
(N1).

---

## 6. Rollback correctness — the whole risk, specified

### 6.1 Why the generic journal already gets it right

`ctx.put(cf, key, value)` records `undo.add(new UndoOp(c, key, get(c, key)))` — the *current* value,
read through the pending-then-RocksDB `get` (`RocksDbIndex.java:2037-2043`, `:2015-2021`). On
rollback, `rollbackTipOnce` replays a block's ops **in reverse**: `previousValue == null → delete`,
else `put previousValue` (`RocksDbIndex.java:772-784`). Consequences for `ASSET_CIP25`:

- **First mint of an asset in the volatile window, then rollback.** `put` recorded `prev = null` ⇒
  rollback deletes the key ⇒ the asset has no metadata again. Correct.
- **Re-mint that overwrites metadata in the volatile window, then rollback.** `put` recorded
  `prev = the earlier metadata blob` ⇒ rollback restores the earlier blob. Correct — the prior
  latest-mint-wins snapshot is restored byte-for-byte. This is the case the leaderboard-staleness bug
  was about, handled here by the value-restoring journal rather than a delete.
- **Two positive mints of the same asset within one block, then rollback.** `forEachMintedCip25`
  emits both in fold order; two `put`s in one batch — the first journals `prev = priorInDb`, the
  second journals `prev = firstValue` (seen via `pending`). Reverse-order undo restores `firstValue`
  then `priorInDb` ⇒ net `priorInDb`; the live value before rollback is the second (latest) mint.
  Both correct.
- **Burn in the volatile window.** `forEachMintedCip25` never emits burns (negative qty,
  `AssetMetadataProjection.java:143-145`) ⇒ no CF write ⇒ nothing to undo. Correct.

### 6.2 `applySettled` needs no journal

`applySettled` runs with `undo == null` (`RocksDbIndex.java:573-575`), so `ctx.put` writes without
journaling (`:2038` guard). That is correct: settled history is append-only and is never rolled back
per-block (`RocksDbRollbackProperties.java:60-61`). The CF is still written (last-write-wins in fold
order), so a from-genesis fold lands the identical final snapshot; only the volatile-window `apply`
path journals.

### 6.3 Failure modes to design against (and test)

- **Under-journaling:** capturing the CF in a *different* WriteBatch than the block's other mutations
  would split the atomic unit and desync tip vs CF on crash. **Mitigation:** capture inside the
  *same* `ctx`/`WriteBatch` as the rest of the block (§5.1), so tip + journal + CF commit atomically
  (`db.write(writeOptions, batch)`, `RocksDbIndex.java:531`).
- **Over-journaling in `applySettled`:** if capture accidentally journaled during settled backfill it
  would bloat the (absent) journal; guarded by the same `undo == null` check.
- **Rollback depth:** the CF journal shares the existing bounded rollback window
  (`maxRollbackDepth`, `RocksDbIndex.java:116-118` LSM analogue / journal eviction
  `appendRollbackOrder`, `:874-889`); a rollback beyond it is already rejected chain-wide, so no new
  boundary is introduced.

### 6.4 Test battery (rules 4/8/9)

1. **Equivalence property (jqwik) — extend `RocksDbRollbackProperties`.** The generator
   (`RocksDbRollbackProperties.java:117-131`, materializer `:137-221`) currently attaches empty aux
   (`btx(...)` uses `new byte[0]`, `:313-315`). Add label-721 aux to mint/re-mint ops (a small set of
   distinct metadata blobs per asset so re-mints change the snapshot), then assert, after a rollback
   to a random earlier tip, that `rocks.cip25Record(asset)` equals a **from-scratch
   `AssetMetadataProjection` recompute over the surviving prefix** for every asset — added to the
   existing `assertEquivalent` surface (`:242-286`). Reference impl = the on-heap
   `AssetMetadataProjection` (independent of RocksDB).
2. **Byte-identical gate (§8).** Fold a fixture chain through (a) `applySettled` + CF read and
   (b) `OnDiskCip25Records.apply`+`seal`; assert identical `Cip25Record` per asset **and** identical
   emitted `cnt_asset_metadata` rows.
3. **Regression** `Regression_<issue>_cip25_cf_stale_after_remint_rollback`: a re-mint updates an
   asset's metadata in the volatile window, a rollback drops it, and `cip25Record` must return the
   *prior* metadata (fails before the CF/journal wiring; passes after) — the direct analogue of the
   leaderboard-staleness regression.
4. **Reopen fidelity:** an index written then reopened reports `cip25ProjectionReady()` and serves
   the same records (mirror `RocksDbReadViewTest` schema-drift + `RocksDbIndexTest` reopen coverage).

---

## 7. Backfill (one-time, for pre-existing indexes)

- **From-genesis default: no separate backfill.** Because §5.1 adds capture to `applySettled`, a node
  building `--backend=rocksdb --from-genesis` (the `idx` production reality) lands the CF as part of
  the normal fold via `IndexIngestor.ingestBackfill → applySettled` (`IndexIngestor.java:75-93`) and
  stamps the marker `current` at `finishSettledBackfill` (`:95-106`, `RocksDbIndex.java:596-603`).
- **Existing v5 store, not re-folded:** two options, pick per operational cost:
  - **(A) Schema bump forces a rebuild.** `SCHEMA_VERSION 5→6` makes an existing v5 store fail open
    (`RocksDbIndex.java:389-391`) ⇒ the operator rebuilds from genesis ⇒ CF free. Heavy (46 GB
    mainnet, hours) but it is the routine the node already runs and it also refreshes every other CF.
  - **(B) Targeted one-time re-fold Main (recommended for a live store).** A small
    `Cip25BackfillMain` opens the RocksDB index read-write **and** the ImmutableDB read-only, folds
    the settled range once via `forEachMintedCip25`, writes `Cf.ASSET_CIP25` (idempotent — `ctx.put`
    last-wins), then stamps `META_CIP25_PROJECTION_VERSION = current`. One fold (~= one export fold,
    the ~2h we pay *today per export*), paid **once**; thereafter every export is fold-free. It does
    **not** touch the 46 GB matches data, so it is cheaper than a full index rebuild.
- **Interaction with the node's from-genesis build:** none adverse — (B) writes only the new CF and a
  marker; a subsequent from-genesis rebuild re-derives the same CF. Run (B) while the node serves off
  the same store via a secondary/checkpoint open (ADR-0039 read modes,
  `RocksDbReadView.java:55-101`) — but (B) is a *writer*, so it must hold the single-writer lock,
  i.e. run it as a maintenance step on the primary, not concurrently with live follow. The cleanest
  production path is to let the **next scheduled from-genesis rebuild** populate it (A-shaped, free),
  and keep (B) as the "don't want to rebuild yet" escape hatch.

**Honest verdict:** free for the from-genesis default; a one-time ImmutableDB re-fold (not a full
index rebuild) for a live store you don't want to re-genesis.

---

## 8. Byte-identical verification gate

The `OnDiskCip25Records` / `AssetMetadataProjection` fold path **stays** as the oracle
(`Cip25RecordSource`, `Cip25RecordSource.java:33-37` — two implementations by design, "byte-for-byte
the same regardless of which source is wired"). The gate, in CI:

1. Build a fixture settled chain (mints, re-mints, burns, v1 + v2 keys, chunked image/description,
   `files`/attributes, empty-vs-nonempty properties).
2. Fold it into a RocksDB index via `applySettled` + `finishSettledBackfill`; open a
   `RocksDbReadView`.
3. Fold the same chain through `OnDiskCip25Records` (`apply` per block, then `seal`).
4. For every asset: assert `view.cip25Record(id)` equals `onDisk.cip25Record(id)` (a
   `Cip25Record` — metadata + slot/block/txId).
5. Run the emit twice — once with `assetMetadata = rocksView`, once with `assetMetadata = onDisk` —
   over the *same* `QueryIndex`, and assert the emitted `cnt_asset_metadata` JSONEachRow rows are
   **identical** (same set, same ascending asset-key order, `emitFromQueryIndex`,
   `CntAssetMetadataSnapshotProjection.java:113-132`).
6. On a real Preview/Preprod ImmutableDB slice: diff a CF-sourced export vs a fold-sourced export
   (`--immutabledb`) — zero row diff. This is the acceptance predicate for enabling fold-free in
   production, synthesised offline first per the CLAUDE.md "synthesize soaks" guidance.

Any drift fails the gate loudly; the fold path remains a permanent fallback (§5.3) so a divergence is
never silently shipped.

---

## 9. Storage / cost trade-offs

| Axis | Today (fold) | With `ASSET_CIP25` CF |
|---|---|---|
| Export metadata path | Fold whole ImmutableDB, ~2h+, swap on `idx` | Co-scan one CF, seconds–minutes, flat heap |
| `--immutabledb` for CNT+metadata | Required | **Optional** |
| Ingest (`apply`/`applySettled`) CPU | — | +aux parse per mint-bearing block (amortised once; == what the export did per run) |
| Disk | 0 | +~1–3 GB (~10M assets, resolver subset) |
| Backfill (existing store) | n/a | free (from-genesis) or one re-fold (live store) |
| Rollback surface | n/a | +1 journaled CF (generic path; §6) |

Net: move a *repeated* multi-hour, swap-inducing fold to a *one-time* incremental capture + a modest
persistent CF. Strongly favourable for the "runs on `idx` without swap" goal.

---

## 10. Risks & mitigations

| Risk | Severity | Mitigation |
|---|---|---|
| **Reorg/rollback drift** (latest-mint-wins under undo) | High | Generic value-restoring journal (§6.1); jqwik equivalence-after-rollback vs `AssetMetadataProjection` recompute; regression (§6.4) |
| Capture semantics drift from the oracle | High | Reuse the *same* `forEachMintedCip25` + a **shared** value codec (§4); byte-identical gate (§8); keep the fold path as fallback |
| Backfill cost for existing live stores | Medium | From-genesis is free; one-time targeted re-fold Main (§7-B) avoids a full rebuild |
| Ingest CPU regression on mint-heavy blocks | Low | Aux already decoded for `PutMetadata`; parse-once optimisation (§5.1); no-aux blocks short-circuit (`AssetMetadataProjection.java:132-135`) |
| Schema bump rejects existing stores | Medium | Intentional (forces rebuild = free backfill); or run the backfill Main to avoid a rebuild |
| Atomicity (CF vs tip on crash) | Medium | Capture inside the block's single `WriteBatch` (§6.3) |

---

## 11. Open questions

- Keep the vestigial 8-byte `sequence` in the shared value layout (simplest reuse of
  `OnDiskCip25Records.decode`) or drop it for the CF variant? (Cosmetic; both decode identically.)
- Backfill default: schema-bump-and-rebuild (A) vs ship the backfill Main (B) as the recommended
  transition. Proposed: **A for the from-genesis fleet, B as the escape hatch.**
- Should `cip25ProjectionReady() == false` with `--immutabledb` present *warn* (degraded) rather than
  silently fold, to surface un-backfilled stores? Proposed: warn, mirroring `warnMissingCip26`
  (`CntDexExportMain.java:668-677`).
