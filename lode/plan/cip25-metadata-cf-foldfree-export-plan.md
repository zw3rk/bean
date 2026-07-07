---
type: Plan
title: "Fold-free CNT export — CIP-25 metadata CF: phased implementation & tests"
date: 2026-07-07
---

<!--
Copyright 2026 zw3rk pte. ltd.
Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
Apache-2.0.
-->

# Fold-free CNT export — CIP-25 metadata CF — implementation & test plan

Companion to [cip25-metadata-cf-foldfree-export-prd.md](cip25-metadata-cf-foldfree-export-prd.md)
(problem, evidence, CF/rollback/backfill/wiring design). This is the ordered, TDD-first
(rule 0, 4/8) build. All paths repo-relative; anchors verified on `master` @ `30c413c97`.

**Module:** `bean-index`. **Golden invariant:** the `OnDiskCip25Records` /
`AssetMetadataProjection` fold path stays as the byte-identical oracle and permanent fallback
(`Cip25RecordSource.java:33-37`).

---

## Phase 0 — shared value codec (refactor under green)

**Goal:** one CIP-25-record value codec reused by the LSM spill and the new CF, so they cannot drift.

1. Extract the value encode/decode in `OnDiskCip25Records.java:137-210` (the resolver-read subset
   layout + `reconstructProperties`/non-empty sentinel, `:212-240`) into a shared
   `Cip25RecordCodec.encode(Cip25Record)` / `decode(byte[]) : Cip25Record` (new file, or static
   methods on `IndexCodecs`). Provide a CF variant without the vestigial 8-byte `sequence` tag, and
   keep `OnDiskCip25Records` calling the LSM variant (with the tag) so its bytes are unchanged.
2. **Tests first:** a codec round-trip unit test (name/image/mediaType/description/ticker/decimals/url
   present + null combinations, empty vs non-empty properties, chunked strings already joined) and a
   test that `OnDiskCip25Records` output is byte-unchanged (guard the refactor).
3. Verify: `nix develop -c gradle :bean-index:test` for the new codec + `OnDiskCip25RecordsTest`
   (existing) stays green.

**Definition of done:** codec shared; `OnDiskCip25Records` behaviour unchanged (existing tests green).

---

## Phase 1 — the CF + capture (write path), TDD

1. **Red — capture/read unit test.** In `RocksDbIndexTest`, apply a block whose one tx mints an asset
   with label-721 aux (build a minimal `IngestBlock` with `auxBytes`, reuse the fixture builders from
   `RocksDbRollbackProperties.java:294-357`). Assert (via a `RocksDbReadView` opened on the store)
   `cip25Record(asset)` returns the expected metadata. Fails (no CF yet).
2. **Green — add the CF + capture:**
   - Add `ASSET_CIP25("assetMetadata")` to the `Cf` enum (`RocksDbIndex.java:144-152`); bump
     `SCHEMA_VERSION 5 → 6` (`:96`) and update the enum-comment ladder.
   - In `apply` (`:519-531`) and `applySettled` (`:573-584`), inside the existing `WriteBatch`/`ctx`
     and before `db.write`, call
     `AssetMetadataProjection.forEachMintedCip25(block, (id, rec) -> ctx.put(Cf.ASSET_CIP25,
     assetKey(id), Cip25RecordCodec.encode(rec)))`. **`ctx.put`, not `putIfAbsent`** (mutable,
     latest-wins; contrast `ASSET_FIRST_MINT` `:721`).
   - Add `META_CIP25_PROJECTION_VERSION` (+ `current`/`rebuilding` state) markers mirroring the holder
     markers (`:104-108`, `:483-489`); stamp `current` at `finishSettledBackfill` (`:596-603`) and in
     the fresh-store `initializeMetadata` write batch (`:364-375`).
3. **Read view:** `RocksDbReadView implements Cip25RecordSource`; add
   `Optional<Cip25Record> cip25Record(AssetId)` (one `Cf.ASSET_CIP25` point-get + `Cip25RecordCodec.decode`,
   mirror `assetSupply` `RocksDbReadView.java:392-399`) and `cip25ProjectionReady()` (mirror
   `readHolderProjectionReady` `:259-266`), refreshed in `refreshState` (`:252-257`).
4. **Negative tests:** aux present but no label-721 (no write); burn-only tx (no write); malformed aux
   (no crash, no write — `Cip25.extractAll` swallows, `Cip25.java:64-68`); v1 hex-text key that does
   not match the mint (skipped, `AssetMetadataProjection.java:46-48`).

**Definition of done:** capture + read + markers land; positive/negative unit tests green;
`RocksDbReadViewTest` schema/CF-count assertions updated for the new CF and green.

---

## Phase 2 — rollback correctness (the whole risk), TDD

1. **Red — regression** `Regression_<issue>_cip25_cf_stale_after_remint_rollback`
   (`.../test/.../regression/`): apply block A (mint asset X, metadata M1), block B (re-mint X,
   metadata M2), assert `cip25Record(X) == M2`; `rollbackTo(A)`; assert `cip25Record(X) == M1` (not
   M2, not empty). Fails if capture is mis-journaled; passes with the §6.1 `ctx.put` journal.
2. **Green:** no new code expected beyond Phase 1 — the generic journal (`:2037-2043`, `:772-784`)
   already restores prior values. If red, the bug is capture-outside-`ctx` (fix: move it inside the
   batch).
3. **Property — extend `RocksDbRollbackProperties`:**
   - Generators: attach a small per-asset set of distinct label-721 aux blobs to mint/multi-mint ops
     (`materializeOp` `:151-207`, `btx` `:313-315`) so re-mints change the snapshot.
   - Oracle: a from-scratch `AssetMetadataProjection` fold over the surviving prefix (blocks `0..k`),
     alongside the existing `InMemoryIndex` oracle (`:91-95`).
   - Assertion: extend `assertEquivalent` (`:242-286`) to compare, for every asset,
     `actual.cip25Record(asset)` (via a `RocksDbReadView` or a direct accessor) against the
     `AssetMetadataProjection` recompute — after the random rollback (`:110-111`).
4. **Reopen fidelity test:** write, close, reopen; `cip25ProjectionReady()` true and records
   unchanged (mirror the settled-tip-reopen test noted at `RocksDbIndex.java:402-405`).

**Definition of done:** regression + jqwik equivalence-after-rollback + reopen tests green; the CF is
proven to track `AssetMetadataProjection` through arbitrary reorg interleavings.

---

## Phase 3 — export wiring (fold-free selection), TDD

1. **Red — `CntDexExportMainTest`:** a `--cnt-only --token-metadata --rocksdb-index` run over a
   pre-built RocksDB store (no `--immutabledb`) emits the expected `cnt_asset_metadata` rows. Fails
   today (`wantMetadata` requires `!cntOnly`, `CntDexExportMain.java:134`; and metadata reads
   `OnDiskCip25Records`).
2. **Green — wire the CF source:**
   - Lift the `!cntOnly` clause so `--cnt-only --token-metadata` is valid; update `validateMode`
     (`:513-559`) accordingly (still reject `--dex-only --token-metadata`, `:529-532`).
   - When `rocksView != null && rocksView.cip25ProjectionReady()`, pass `rocksView` as the
     `Cip25RecordSource` to `writeMetadataRows` (`:255-258`, `:774-782`) and **skip** building
     `OnDiskCip25Records` + the metadata fold. In `--cnt-only` no `ImmutableDb` opens (`:143`).
   - **Fallback:** `cip25ProjectionReady() == false` → if `--immutabledb` present, fold as today
     (unchanged); else fail fast with an actionable message (mirror the `holderProjectionReady`
     message `:718-722`). Optionally `warn` when folding an un-backfilled store (mirror
     `warnMissingCip26` `:668-677`).
3. **Guard tests:** DEX / DEX+metadata runs still require and open `--immutabledb` (N1); the fold path
   still works when selected; the `--immutabledb`-present fallback matches the CF path row-for-row.

**Definition of done:** fold-free `--cnt-only --token-metadata --rocksdb-index` works without
`--immutabledb`; DEX unaffected; fallback preserved; `CntDexExportMainTest` green.

---

## Phase 4 — byte-identical gate (CI)

1. `Cip25CfVsFoldEquivalenceTest` (new, `test` source set): fixture chain (mints, re-mints, burns, v1
   + v2 keys, chunked image/description, `files`/attributes, empty vs non-empty properties) folded
   into (a) RocksDB via `applySettled`+`finishSettledBackfill` → `RocksDbReadView`, and (b)
   `OnDiskCip25Records.apply`+`seal`. Assert `cip25Record` identical per asset (PRD §8.4) **and** the
   emitted rows identical when the same `QueryIndex` is emitted with each source (PRD §8.5,
   `CntAssetMetadataSnapshotProjection.emitFromQueryIndex` `:77-92`).
2. Optional integration slice (`integrationTest`): over a real Preview/Preprod ImmutableDB slice, diff
   a CF-sourced export vs a `--immutabledb` fold export — zero row diff (PRD §8.6). This synthesises
   the production acceptance predicate offline (CLAUDE.md "synthesize soaks").

**Definition of done:** equivalence gate green in CI; the fold path is a permanent oracle/fallback.

---

## Phase 5 — backfill for existing stores

1. **From-genesis fleet (default, free):** ship Phase 1 capture; the next `--from-genesis`
   `--backend=rocksdb` build populates the CF via `IndexIngestor.ingestBackfill → applySettled`
   (`IndexIngestor.java:75-106`). No extra tooling. Document in
   [rocksdb-operational-performance.md](rocksdb-operational-performance.md).
2. **Escape hatch — `Cip25BackfillMain` (only if a live store must not be re-genesis'd):**
   - Opens the RocksDB index **read-write** (single-writer lock) + the ImmutableDB **read-only**;
     folds the settled range once via `forEachMintedCip25`; `ctx.put(Cf.ASSET_CIP25, …)` (idempotent);
     stamps `META_CIP25_PROJECTION_VERSION = current`.
   - Must run as a maintenance step on the primary (it writes) — **not** concurrently with live
     follow. Print progress every N blocks; one fold ≈ one export fold (~2h mainnet), paid once.
   - Tests: on a small fixture ImmutableDB, `Cip25BackfillMain` then a `RocksDbReadView` returns the
     same records as an in-line fold; re-running is idempotent (no change, marker stays `current`).
3. **Schema-bump path (A):** `SCHEMA_VERSION 5→6` already rejects a stale store on open
   (`RocksDbIndex.java:389-391`); document that the intended remediation is a from-genesis rebuild
   (free CF) — or run `Cip25BackfillMain` to avoid the rebuild.

**Definition of done:** from-genesis stores self-populate; a documented one-time path exists for live
stores; both verified against the oracle.

---

## Phase 6 — docs, gates, integrate

1. Update the PRD/plan status; note the new CF in
   [cntdex-export-rocksdb-primary-prd.md](cntdex-export-rocksdb-primary-prd.md) and ADR-0039's CF
   inventory (`lode/decisions/0039-rocksdb-primary-index-backend.md`).
2. `USAGE.md` (or the cnt-dex export runbook): the fold-free invocation
   `cntDexExport --network <net> --rocksdb-index <dir> --cnt-only --token-metadata --out-dir <dir>`
   (no `--immutabledb`), and the backfill Main invocation.
3. Run `nix develop -c make verify-rules` (spotless header, test-pairing, dep-direction) and the full
   `:bean-index:check`. Re-verify after rebase onto `master` (PRD §semantic-rebase).
4. Commit per concern (rule 12): (a) shared codec, (b) CF + capture + read view, (c) rollback tests,
   (d) export wiring, (e) byte-identical gate, (f) backfill Main, (g) docs.

---

## Sequencing & effort

| Phase | Deliverable | Rough size | Risk |
|---|---|---|---|
| 0 | shared value codec | S | Low |
| 1 | CF + capture + read view + markers | M | Low–Med |
| 2 | rollback regression + jqwik + reopen | M | **High (the risk)** |
| 3 | export selection + fallback | S–M | Med |
| 4 | byte-identical gate | S | Low |
| 5 | backfill (free + Main) | M | Med (ops) |
| 6 | docs + gates + integrate | S | Low |

Phases 0→4 are the correctness core and can land before any production rollout; Phase 5 gates the
operational cutover on `idx`. Phase 2 is where review effort concentrates.

---

## Acceptance (Definition of Done, per CLAUDE.md)

- red→green→refactor throughout; positive + negative tests before impl (rules 0, 4/8).
- Regression test for the reorg-staleness class committed before its fix (rule 9).
- Byte-identical `cnt_asset_metadata` gate green; the fold path retained as oracle/fallback.
- `--cnt-only --token-metadata --rocksdb-index` runs with **no** `--immutabledb`.
- Apache-2.0 headers; no banned trailers; `lode/` updated; `make verify-rules` green.
