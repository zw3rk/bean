---
type: Runbook
title: "RocksDB-primary export flip — validate (B3), flip the default (B4), retire the LSM (B5)"
---

# RocksDB-primary export flip runbook

- **Date:** 2026-07-07
- **Decision / PRD / plan:** [ADR-0039](../decisions/0039-rocksdb-primary-index-backend.md) ·
  [cntdex-export-rocksdb-primary-prd.md](../plan/cntdex-export-rocksdb-primary-prd.md) ·
  [cntdex-export-rocksdb-primary-plan.md](../plan/cntdex-export-rocksdb-primary-plan.md)
- **Related:** [ADR-0030](../decisions/0030-analytics-index-lsm.md) (the LSM engine — stays),
  [ADR-0037](../decisions/0037-bean-index-zero-downtime-restart.md) (the RocksDB single-writer lock this
  clears), [projection-foundation-reload-guard.md](projection-foundation-reload-guard.md) (the public
  CNT reload guard whose §6 this flip updates).

This runbook operationalizes **Track B** of ADR-0039 for the analytics export (`CntDexExportMain`):
migrate the `sentry.cnt_asset` / `cnt_asset_metadata` / DEX-row materialization from reading the 487 GB
offline-only LSM (`--off-heap-index`) to reading the live serving node's 46 GB RocksDB store
(`--rocksdb-index`, secondary mode) as the **primary** source, with the LSM kept as the explicit
fallback + correctness oracle.

**Landing state (what is already on `master`).** The RocksDB read path landed **opt-in**:
`CntDexExportMain` accepts `--rocksdb-index` / `--rocksdb-read-mode` / `--rocksdb-secondary-dir`
(`bean-index/.../CntDexExportMain.java:90-96`), mutually exclusive with `--off-heap-index`
(`CntDexExportMain.java:91-94`); it emits from the maintained projections via
`writeCntRowsFromRocksDb` (`CntDexExportMain.java:697-718`) over `RocksDbReadView`
(`bean-index/.../RocksDbReadView.java`); and the byte-identical logic oracle test
`RocksDbVsLsmCntExportTest` (`bean-index/src/test/.../RocksDbVsLsmCntExportTest.java`) is green. The
**default is still the LSM** — the ops scripts and reload-guard §6 still hardcode `--off-heap-index`
(`scripts/cip26-cnt-reload.sh:368`, `projection-foundation-reload-guard.md` §6). This runbook is the
sequence **B3 (validate) → B4 (flip the default) → B5 (retire the LSM from the export default)**.

> **Scope note.** ADR-0039 is currently on `master`; this runbook is authored on
> `cardanoscan-compat-surface`. All source `file:line` anchors below are as they exist on `master`. The
> main agent reconciles the branches; do not run `git`/`lode-index` from this runbook's authoring.

---

## 1. Context — the two backends and why RocksDB is fast

There are **two** full-history indexes on the indexer box (`idx`, ~62 GB RAM; the node heaps total
~50 GB — PRD §2 "Memory cap"):

| | Store | Path (mainnet) | Size | Who writes it | Who reads it today |
|---|---|---|---|---|---|
| **RocksDB** (`--backend=rocksdb`) | primary serving store | `/srv/bean-index/rocksdb/mainnet/current` | 46 GB Snappy | the **live serving node**, folded from genesis (holds the exclusive single-writer lock) | serving-node queries |
| **LSM** (`OffHeapIndex` / ADR-0030) | offline export store | `/srv/bean-index/fg/mainnet-lsm-idx` | 487 GB | a from-genesis LSM build (`scripts/cip26-cnt-reload.sh:114`) | `CntDexExportMain --off-heap-index` |

**Why the export historically read the LSM, not the node's RocksDB.** The serving node holds RocksDB's
**exclusive single-writer lock** on `current` (ADR-0037 §Forces: two instances cannot `RocksDB.open()`
the same dir). A coexisting export could not open it, so the export kept a **separate** 487 GB LSM copy
alive purely to serve itself, and recomputed CIP-68 holder counts on every run with a full **sort-merge**
of the `matches` + `spentAt` iterators (`CntDexExportMain.java` `writeCntRowsFromOffHeap` /
`holderCounts`, retained as the fallback).

**Why RocksDB is the right primary — the projections are precomputed.** RocksDB already maintains, per
asset, `Cf.ASSET_HOLDER_COUNT` (distinct-holder tally), `Cf.ASSET_SUPPLY`, and `Cf.ASSET_FIRST_MINT`,
updated incrementally by `apply` and rebuilt at `finishSettledBackfill` (`RocksDbIndex.java:531-539`,
`:577-584,1476-1503`). So the export's most expensive step — the holder sort-merge — **does not run at
all** on the RocksDB path. `writeCntRowsFromRocksDb` collapses the whole CNT emit to a **co-scan of
three small projection CFs**: `RocksDbReadView.forEachPositiveAsset` streams `ASSET_SUPPLY` keeping
`signum > 0`, batches the `ASSET_FIRST_MINT` + `ASSET_HOLDER_COUNT` joins through `multiGetAsList`, and
never touches the 46 GB `matches`/`byAsset` data (`RocksDbReadView.java:448-502`; `assetHolderCount` is a
single point get, `:426-433`). Fast because the answer is precomputed, not because 46 GB < 487 GB.

**The coexistence mechanism — RocksDB secondary.** `RocksDbReadView.openSecondary` uses
`RocksDB.openAsSecondary` (`RocksDbReadView.java:152-158`): a read follower that **does not contend for
the primary's write lock**, shares the primary's SST files read-only, writes only a small `secondaryDir`
info-log (**~0 extra disk**), and refreshes on demand via `catchUp()` → `tryCatchUpWithPrimary`
(`:212-226`). Its block cache defaults to a small **256 MB** (`RocksDbSchema.java:50`,
`DEFAULT_READ_BLOCK_CACHE_BYTES = 256L << 20`), overridable via `BEAN_INDEX_ROCKSDB_BLOCK_CACHE_MB` /
`-Dbean.index.rocksdb.blockCacheMb` (`RocksDbSchema.java:70-82`), with `fillCache(false)` on the scan
(`RocksDbReadView.java:460`). Read-only mode (`RocksDB.openReadOnly`, `:159-161`) is a one-shot static
snapshot; `catchUp()` is a no-op there (`:214`).

---

## 2. B3 — real-data validation (byte-identical vs the LSM oracle)

**Goal.** Prove the RocksDB-sourced CNT export emits the **same** `cnt_asset` rows as the LSM path on
real mainnet data, before making it the default. Both fold the same from-genesis ImmutableDB, so at the
**same tip** they must be byte-identical (PRD §5).

### 2.0 The logic oracle is already green (no infra)

The primary correctness gate is the **synthetic ground-truth** test
`RocksDbVsLsmCntExportTest.cntAssetRowsAreByteIdenticalRocksDbVsLsm`
(`RocksDbVsLsmCntExportTest.java:74-110`): it folds a hand-computable corpus into both a `RocksDbIndex`
and an `OffHeapIndex`, runs `writeCntRowsFromRocksDb` vs the LSM `emitFromOffHeap`, and asserts
`assertEquals(lsmRows, rocksRows, "cnt_asset rows must be byte-identical (LSM is the oracle)")`
(`:95`). It injects exactly the edge cases a real-chain divergence comes from: multi-address holder
(`GAMMA` → `holder_count:2`, `:98-100`), positive-supply-but-zero-holders (`SPENDY`, `:101-103`),
burn-to-zero drop (`OMEGA` not emitted, `:104-106`), CIP-26 ticker (`DELTA`, `:107-109`); metadata
provenance (CIP-25/26/68) and DEX context parity are covered by the two sibling tests
(`:112-148`, `:150-186`). Run it first — it is CI-able and needs neither the 487 GB LSM nor the live node:

```bash
nix develop -c gradle :bean-index:test \
  --tests "com.zw3rk.bean.index.RocksDbVsLsmCntExportTest" \
  --offline --console=plain
```

Green here means the emit **logic** is proven identical. B3 below is the **real-data** confirmation that
the two production stores agree at scale.

### 2.1 The tip-alignment subtlety (the whole point of B3)

The live RocksDB store is **ahead** of the from-genesis LSM build tip. The LSM
(`/srv/bean-index/fg/mainnet-lsm-idx`) was built to some tip `T` (the `mainnet-fg.db` build point); the
node's RocksDB `current` keeps folding settled history past `T`. A secondary that `catchUp()`s to the
primary's last flushed manifest therefore holds assets minted **after** `T` that the LSM has never seen.
**A naive diff of the two full exports will show tail differences — those are legitimate catch-up delta,
not bugs** (PRD §5.3). The comparison **must** pin both sides to the same tip. Two ways:

**(a) Frozen checkpoint at the LSM tip (isolated, exact).** Take a `Checkpoint.createCheckpoint` of the
RocksDB store frozen at the LSM's build tip `T`, then export against the checkpoint dir in read-only mode
(`--rocksdb-index=<checkpoint-dir> --rocksdb-read-mode=readonly`). Both stores are then frozen at `T` and
independently openable, so a full-export diff is exact. **⚠ Not yet wired — see Gaps.** `Mode` has only
`SECONDARY`/`READ_ONLY` (`RocksDbReadView.java:84-87`); there is no `--rocksdb-checkpoint` flag and no
in-node `Checkpoint.createCheckpoint` trigger on `master` (grep-confirmed absent). Until that lands,
option (a) requires a checkpoint created out-of-band (a filesystem/LVM snapshot of `current` taken while
the node is quiesced, then opened read-only). Prefer option (b) for the first pass.

**(b) Settled-subset equality (works with the landed code today).** Run the RocksDB secondary export and
the LSM export, then compare **only assets settled at or before `T`** (first-mint slot `≤` the LSM tip
slot) and assert the LSM rows are a **byte-identical subset** of the RocksDB rows. Concretely: sort both
`cnt_asset` JSONEachRow outputs by `(policy_id, asset_name)`; filter the RocksDB output to
`first_mint_slot ≤ slot(T)`; assert `lsm_rows == rocks_rows_filtered` on the stable fields (`network`,
`policy_id`, `asset_name`, `fingerprint`, `supply`, `holder_count`, `first_mint_slot`). The CIP-26
fields (`ticker`, `decimals`, `name`) come from the same registry files (`CntAssetRows.java`), so are
identical by construction.

### 2.2 Run the RocksDB export (secondary) alongside the LSM export

Both can run concurrently — secondary mode does not touch the LSM and does not contend for the node's
lock (§6). Use a **capped block cache** and an explicit scratch `secondaryDir` on the big disk:

```bash
# RocksDB secondary export (primary candidate). Coexists with the live node — no lock contention.
BEAN_INDEX_ROCKSDB_BLOCK_CACHE_MB=256 nix develop -c gradle :bean-index:cntDexExport \
  -PcntDexExportArgs="--network=mainnet --cnt-only \
    --rocksdb-index=/srv/bean-index/rocksdb/mainnet/current \
    --rocksdb-read-mode=secondary \
    --rocksdb-secondary-dir=/srv/bean-index/scratch/rocks-secondary-mainnet \
    --cip26-dir=/srv/bean-index/cip26-registry/mappings \
    --out-dir=/srv/bean-index/backfill/cnt-rocks-<RUN_ID>"

# LSM oracle export (same registry, same tip source).
nix develop -c gradle :bean-index:cntDexExport \
  -PcntDexExportArgs="--network=mainnet --cnt-only \
    --off-heap-index=/srv/bean-index/fg/mainnet-lsm-idx \
    --cip26-dir=/srv/bean-index/cip26-registry/mappings \
    --out-dir=/srv/bean-index/backfill/cnt-lsm-<RUN_ID>"
```

Then diff per §2.1: `sort` both `cnt_asset.jsonl` by `(policy_id, asset_name)`; for option (b) filter the
RocksDB side to `first_mint_slot ≤ slot(T)` and assert the LSM side is a byte-identical subset.

### 2.3 Acceptance predicate for B3

B3 passes when **all** hold:

1. `RocksDbVsLsmCntExportTest` is green (logic oracle; §2.0).
2. On real mainnet data, the tip-aligned comparison (§2.1) shows **zero** differences on the stable
   fields across the settled asset set (option (b) subset equality, or option (a) exact frozen-tip diff
   once the checkpoint trigger lands).
3. `RocksDbReadView.holderProjectionReady()` is **true** for the live store (`RocksDbReadView.java:250`)
   — i.e. the store was built through `finishSettledBackfill`; otherwise `writeCntRowsFromRocksDb`
   refuses and demands the LSM fallback (`CntDexExportMain.java:699-703`). Confirm before trusting any
   RocksDB row count.
4. The secondary export did **not** disrupt the live node (no lock error, node RSS/heap unchanged — §6).

Only after B3 passes do B4/B5 proceed.

---

## 3. B4 — flip the default to RocksDB (gated on B3)

Once B3 is green, make `--rocksdb-index` the **default** source and `--off-heap-index` the **explicit
fallback**. There are two layers; do the ops layer first (reversible, no rebuild), then optionally the
in-binary default.

### 3.1 Ops layer (the real production flip — do this first)

The production CNT reload is `scripts/cip26-cnt-reload.sh`, which today hardcodes the LSM in its
`export_args` (`scripts/cip26-cnt-reload.sh:368`, `--off-heap-index=$OFF_HEAP_INDEX`, defaulted at
`:113-114` to `/srv/bean-index/fg/<net>-lsm-idx`). Flip it (per plan Phase 5):

- Default the export to
  `--rocksdb-index=/srv/bean-index/rocksdb/<net>/current --rocksdb-read-mode=secondary`
  (replace the `--off-heap-index=$OFF_HEAP_INDEX` line in `export_args`, `:363-370`), with
  `--off-heap-index` kept as a documented **env override** (`OFF_HEAP_INDEX=…`) for the fallback path.
- Export `BEAN_INDEX_ROCKSDB_BLOCK_CACHE_MB=256` in the reload wrapper so the secondary never pressures
  the node (§6).
- Point the secondary scratch dir at the big disk (`--rocksdb-secondary-dir=/srv/bean-index/scratch/…`).
- Mirror the same swap in `projection-foundation-reload-guard.md` **§6** (the metadata/CNT export
  snippets at `projection-foundation-reload-guard.md:58,76,117,133,310` all hardcode
  `--off-heap-index=/srv/bean-index/fg/mainnet-lsm-idx`) and in `USAGE.md` (the RocksDB block already
  documents the flags at `USAGE.md:346-371`; update the "opt-in" framing to "default").

Because `secondary` mode coexists with the live writer, this ops flip is safe to stage on one network
first (validate the emitted rows against the previous LSM reload before promoting the ClickHouse table).

### 3.2 In-binary default (optional — the exact source-selection spot)

If the default is to live in the binary (not just the scripts), the exact spot is
`CntDexExportMain.main` index resolution + the CNT-branch selection:

- Resolution (`CntDexExportMain.java:86-96`): `offHeapIndex` and `rocksDbIndex` are both parsed from opts
  and are mutually exclusive (`:91-94`). To make RocksDB the default, resolve a **default**
  `--rocksdb-index=/srv/bean-index/rocksdb/<net>/current` when **neither** index flag is passed, and keep
  `--off-heap-index` as the explicit override.
- Error site (`CntDexExportMain.java:219-221`): the current `--cnt-only requires --off-heap-index=<dir>
  or --rocksdb-index=<dir>` guard would be replaced by the resolved default (or kept as the last-resort
  error if the default RocksDB dir is absent).
- Emit branch (`CntDexExportMain.java:231-253`): unchanged — `rocksView != null` already routes to
  `writeCntRowsFromRocksDb` (`:235`), else LSM/`memory`. Only the **selection of which view is opened**
  moves; the emit branches stay.

The lower-risk choice is **3.1 only** (scripts default to `--rocksdb-index`, no code change), keeping the
binary's flags neutral so the fallback is a pure flag swap. Choose per operator preference; document
whichever in `USAGE.md`.

### 3.3 Re-verify after the flip

- `nix develop -c gradle :bean-index:test --offline --console=plain` (the whole module; ensures
  `RocksDbReadViewTest`, `RocksDbSchemaTest`, `CntDexExportMainTest`, and `RocksDbVsLsmCntExportTest`
  stay green).
- Run one real reload through the flipped `cip26-cnt-reload.sh` on a single network; diff its
  `cnt_asset.jsonl` against the last LSM reload (tip-aligned, §2.1) before the atomic ClickHouse table
  rename promotes it (`projection-foundation-reload-guard.md` §"atomic table rename").
- `nix develop -c make verify-rules` (license/header/shellcheck/dep-direction gates) if scripts changed.

### 3.4 B4 ops flip — LANDED (branch `feat/cntdex-b4-flip-rocksdb-default`)

The ops-layer flip (§3.1) is done; the in-binary default (§3.2) was deliberately **not** taken — the
scripts own the default, the binary flags stay neutral (no guessed deployment-specific RocksDB path).

**What changed:**

- **`scripts/cip26-cnt-reload.sh`** — the production CNT reload now DEFAULTS to RocksDB. Source
  selection precedence: `--source`/`BEAN_EXPORT_SOURCE` (explicit) → an LSM signal (`--off-heap-index`
  / `OFF_HEAP_INDEX`) ⇒ `lsm` → default `rocksdb`. On the RocksDB path it resolves
  `--rocksdb-index=/srv/bean-index/rocksdb/<net>/current --rocksdb-read-mode=secondary
  --rocksdb-secondary-dir=/srv/bean-index/scratch/rocks-secondary-<net>` and exports
  `BEAN_INDEX_ROCKSDB_BLOCK_CACHE_MB=256`. The resolved source is recorded in
  `cnt-reload-evidence.properties` (`export_source=…`) and printed by `--dry-run`.
- **`scripts/test/cip26-cnt-reload-test.sh`** — new coverage for the default→RocksDB resolution, both
  escape hatches, the ambiguous-both-indexes / invalid-`--source` rejections, a real RocksDB
  export-only run (asserts the emitted flags + the 256 MB block-cache env), and the missing-primary-dir
  failure. The pre-existing LSM assertions stay green (they pass `--off-heap-index`, which now selects
  the fallback).
- **`projection-foundation-reload-guard.md`** §3 (CNT reload) + §6 (metadata export) show RocksDB
  primary + the LSM fallback; §2 SundaeSwap V3 is annotated LSM-only.
- **`CntDexExportMain.java`** / **`USAGE.md`** — docs/help reframed to RocksDB-primary; no behavior
  change (both flags stay, mutually exclusive).

**Reversibility:** one flag/env reverts the whole thing to the LSM oracle — `BEAN_EXPORT_SOURCE=lsm`,
`--source=lsm`, or passing `--off-heap-index=<dir>`. Nothing is removed; the LSM engine + oracle test
are untouched.

**Box-capacity caveat — the `--cnt-only` reload is fold-free, but the `--token-metadata` export is
NOT.** The flipped CNT reload (`--cnt-only`) reads only the precomputed `ASSET_SUPPLY` /
`ASSET_FIRST_MINT` / `ASSET_HOLDER_COUNT` projections and folds **nothing** — that is the genuine
emit-speed + 46 GB-vs-487 GB disk win. The **metadata** export (`--token-metadata`, guide §6),
however, STILL folds `--immutabledb` for CIP-25 via `AssetMetadataProjection` on **either** source, so
pointing it at `--rocksdb-index` does **not** reduce the from-genesis fold/heap footprint that
swap-thrashed `idx`; there the RocksDB win is only emit-speed + disk. Making the metadata export truly
light — sourcing CIP-25 from the RocksDB `mintHistory`/`asset_history` CF instead of folding
`--immutabledb` — is a **separate future task**, explicitly out of scope for the B4 CNT flip
([fold-free CIP-25-as-CF export PRD](../plan/cip25-metadata-cf-foldfree-export-prd.md) +
[plan](../plan/cip25-metadata-cf-foldfree-export-plan.md), #96). Do not conflate the two.

---

## 4. B5 — retire the 487 GB LSM from the export default (disk win; gated on B4 + soak)

Once B4 is proven and **soaked** (several reload cycles on RocksDB-default with byte-identical promotion,
plus DEX-context parity re-validated on the RocksDB view — the WINGRIDERS_V2 / SundaeSwap-V3 path, PRD
§6), the 487 GB LSM can be dropped **from the export's default build** to reclaim disk (plan Phase 6).

**Stop building / relying on (for the export):**

- The per-reload **from-genesis LSM build** of `/srv/bean-index/fg/<net>-lsm-idx` (487 GB). After a soak,
  stop building it for the export and reclaim the disk.
- The **holder sort-merge** as the production path — it stays only as the fallback/oracle, never the
  default.

**Keep (do NOT remove):**

- The **LSM engine** itself (`OffHeapIndex` / `LsmSortedStore`, ADR-0030) — it is the from-genesis
  *build* structure and the `lsm` serving backend; ADR-0030 stands.
- The `--off-heap-index` **fallback** in `CntDexExportMain` (`:91-94,246-252`) and the reload wrapper's
  `OFF_HEAP_INDEX` override — still needed as (i) the byte-identical **oracle**, (ii) the path for a
  RocksDB store whose holder projection is not `current`
  (`holderProjectionReady()==false` → refuse + fall back, `CntDexExportMain.java:699-703`), and (iii)
  until DEX-context parity on RocksDB is proven.
- `writeCntRowsFromOffHeap` / `holderCounts` (the sort-merge) — the fallback + oracle. Do not delete.
- `RocksDbVsLsmCntExportTest` — it needs both engines to keep asserting byte-identity.

B5 is a **default + disk** change, not a capability removal: the LSM path must still run on demand.

---

## 5. Rollback at each stage

| Stage | Symptom | Rollback |
|---|---|---|
| **B3** | Secondary export errors, or the node shows lock/RSS disturbance | Kill the export process (secondary holds no lock on `current`; nothing to unwind). Remove `--rocksdb-secondary-dir` scratch. No node action needed. |
| **B4 (ops)** | RocksDB reload diverges from the LSM oracle, or ClickHouse rows look wrong | Revert the `cip26-cnt-reload.sh` `export_args` swap (re-point to `--off-heap-index=$OFF_HEAP_INDEX`, `:368`) — or, without editing, run the wrapper with `OFF_HEAP_INDEX=/srv/bean-index/fg/<net>-lsm-idx` and drop `--rocksdb-index`. Re-promote from an LSM reload. |
| **B4 (binary)** | The in-binary default resolves wrongly | Revert the default-resolution change at `CntDexExportMain.java:86-96` (back to opt-in); rebuild. The flags remain, so `--off-heap-index` selects the LSM immediately. |
| **B5** | A regression needs the LSM after it was reclaimed | The LSM is rebuildable from genesis (`scripts/cip26-cnt-reload.sh` build path); re-run the build to `/srv/bean-index/fg/<net>-lsm-idx`, then re-point the wrapper. This is why B5 is gated on a soak — the reclaim is reversible but slow. |

At every stage the fallback is a **flag/env swap**, and the LSM engine + oracle test are never removed —
so the safety net is always one invocation away.

---

## 6. Ops specifics & safety (the live node must NOT be disturbed)

The indexer box runs the **3 production serving nodes** (one per network), each holding RocksDB's
**exclusive single-writer lock** on its `/srv/bean-index/rocksdb/<net>/current` (ADR-0037 §Forces). The
export must coexist without touching that lock.

- **Paths.** Primary (do not open read-write): `/srv/bean-index/rocksdb/<net>/current`. LSM fallback:
  `/srv/bean-index/fg/<net>-lsm-idx`. Secondary scratch info-log: an operator-chosen
  `--rocksdb-secondary-dir` on the big disk (defaults to an auto-removed temp dir,
  `RocksDbReadView.openSecondary`, `:123-133`).
- **Secondary coexistence — the safety mechanism.** `openSecondary` → `RocksDB.openAsSecondary`
  (`RocksDbReadView.java:152-158`) **never acquires** the primary's `current/LOCK`; it shares the SSTs
  read-only and writes only to `secondaryDir`. Refresh is explicit `catchUp()` →
  `tryCatchUpWithPrimary` (`:212-226`), called once at open (`CntDexExportMain.java:730`). This is the
  only mode safe against a live, compacting writer (read-only can race a compaction file deletion —
  ADR-0039 §Consequences); use `--rocksdb-read-mode=secondary` (the default) in production.
- **Confirm no lock contention.** Before/after the export: the node process still owns `current/LOCK`
  (unchanged owner/mtime); the export never logs a RocksDB `IOException: lock hold by current process`
  (a secondary that mistakenly opened the primary read-write would). A clean secondary open + a non-empty
  `cnt_asset.jsonl` with `holderProjectionReady()==true` confirms coexistence. `openAsSecondary` only
  reads the manifest/WAL, so the node's write path is untouched.
- **Memory caps on the 62 GB box.** The node heaps total ~50 GB (PRD §2). Cap the secondary's block cache
  small — default **256 MB** (`RocksDbSchema.java:50`), set explicitly via
  `BEAN_INDEX_ROCKSDB_BLOCK_CACHE_MB=256` (or `-Dbean.index.rocksdb.blockCacheMb=256`,
  `RocksDbSchema.java:70-82`). The CNT emit only co-scans three tiny projection CFs with
  `fillCache(false)` (`RocksDbReadView.java:460`), so it never faults the 46 GB data blocks into cache.
  Keep the export JVM heap modest (the co-scan is streaming; nothing accumulates on-heap beyond a
  4096-key batch, `RocksDbReadView.java:456-475`).
- **Freshness is flush-bounded (advertise, don't assume tip-current).** A secondary sees the primary's
  data only up to its last **flushed** manifest/WAL at `catchUp()`; unflushed memtable rows are invisible
  until the writer flushes (128 MB write buffer / on close). For a **settled** export (it materializes
  history well behind the live tip) this is correct, but never treat a secondary export as tip-current
  (ADR-0039 §Consequences; PRD §2).
- **Schema pinning.** The secondary opens the full 24-CF descriptor list at the writer's
  `SCHEMA_VERSION` (`RocksDbSchema.java:42`, `RocksDbReadView.java:190-205`); a CF/schema drift fails the
  open **loudly** rather than reading garbage. If the node's schema version moves, the export fails fast —
  rebuild the export against the matching version.

---

## Gaps found in the ADR/PRD/plan vs the landed code

These are discrepancies between the design docs and what is actually on `master` — flag them before
relying on B3 option (a) or the "checkpoint" read-mode:

1. **No `Checkpoint.createCheckpoint` trigger anywhere.** ADR-0039 decision point 3, PRD §5.2, and plan
   Phase 4 ("Wire the checkpoint trigger: a tiny in-node admin entrypoint") describe a frozen-tip
   checkpoint as the exact-diff mechanism, but `grep` finds **no** `Checkpoint`/`createCheckpoint`/
   `--rocksdb-checkpoint` usage in `bean-index` or `scripts` on `master`. B3 option (a) is therefore not
   executable from the binary yet — use option (b) settled-subset equality, or an out-of-band FS snapshot.
2. **`Mode` has no `CHECKPOINT`; `--rocksdb-read-mode` rejects `checkpoint`.** `RocksDbReadView.Mode` is
   only `SECONDARY`/`READ_ONLY` (`RocksDbReadView.java:84-87`), and `rocksReadMode` throws on anything
   but `secondary`/`readonly` (`CntDexExportMain.java:734-744`) — contradicting the PRD §2 table's
   "(c) Checkpoint" read-mode and the plan Phase 3 `--rocksdb-checkpoint` flag. (The plan's own note that
   "CHECKPOINT is just a READ_ONLY open of an independent checkpoint dir" is the intended workaround, but
   the dir still has to be created by something that does not exist yet.)
3. **No frozen-tip diff harness.** Plan Phase 4/5 list `scripts/cntdex-rocksdb-vs-lsm-diff.sh`; it is not
   on `master`. The §2.2 diff must be done by hand (sort + filter + compare) until the harness lands.
4. **Default-flip is entirely unstarted (expected, but note the exact hardcoded sites).** B4/plan
   Phase 5 targets are all still LSM-hardcoded: `scripts/cip26-cnt-reload.sh:368` (and its default at
   `:113-114`), and `projection-foundation-reload-guard.md` §6 at lines 58, 76, 117, 133, 310. `USAGE.md`
   already documents the RocksDB flags (`:346-371`) but frames them as "OPT-IN alongside the still-default
   `--off-heap-index`".
5. **DEX-context parity on RocksDB is asserted only synthetically.** `RocksDbVsLsmCntExportTest`
   `dexPoolAndSwapRowsAreByteIdenticalAcrossContextIndex` (`:150-186`) covers a WINGRIDERS_V2 fixture,
   but ADR-0039 / PRD §6 make real-data DEX-context parity an explicit **B5 gate** — do not drop the LSM
   fallback for the DEX path on the synthetic test alone.

---

## Appendix — checkpoint trigger + frozen-tip diff harness landed (B3 option (a) now executable)

> **Branch `feat/cntdex-rocksdb-checkpoint`** (off `master`). This closes Gaps 1–3 above: the on-demand
> checkpoint mode is now wired end-to-end. Source `file:line` anchors below are as they exist on this
> branch. Anchors in §1–§6 above still reference `master`; reconcile when integrating.

### The node-lock crux — resolved empirically (the whole point of option (a))

`Checkpoint.createCheckpoint` needs an **open** RocksDB handle, and the live serving node holds the
exclusive single-writer lock on `current` (ADR-0037), so the export cannot open the primary read-write
to snapshot it. The question was: can a **follower** (secondary / read-only) checkpoint instead? Pinned
empirically against `rocksdbjni:10.10.1` in `RocksDbCheckpointTriggerTest.onlyTheLivePrimaryFreezesTheCurrentTip`:

- **(a) Secondary / read-only `createCheckpoint` does NOT throw** — a follower *can* create a checkpoint
  in this version. But it is **not viable for a tip-aligned freeze**: a secondary snapshot is
  **flush-bounded** — it freezes the primary's *last-flushed* manifest, and the primary's unflushed
  memtable tip is **invisible** (the test asserts the freshly-applied `SECOND` mint is absent from a
  secondary checkpoint but present via the primary). Read-only additionally races primary compaction
  file-deletion (ADR-0039 §Consequences). So neither follower freezes a *comparable, current* tip.
- **(b) The live primary is the viable path (WIRED).** `RocksDbIndex.checkpoint(Path)`
  (`RocksDbIndex.java:1862`) runs under the same monitor as `apply`, **flushes WAL + memtable into SSTs
  first**, then `Checkpoint.create(db).createCheckpoint(...)` — so it captures the *current, consistent*
  tip atomically. The node exposes it via a small admin hook; the export opens the resulting dir
  read-only. This is what landed.
- **(c) Operator-run** stays available as the manual fallback (a filesystem/LVM snapshot of `current`
  while quiesced), but is no longer required — the node-side trigger makes it a one-call operation.

### What landed

- **Read mode.** `RocksDbReadView.Mode.CHECKPOINT` + `RocksDbReadView.openCheckpoint(Path)`
  (`RocksDbReadView.java:100,160`) — a read-only open (`case READ_ONLY, CHECKPOINT ->`,
  `RocksDbReadView.java:183`) of an **independent** checkpoint dir: no live primary, no compaction race,
  no lock; `catchUp()` is a no-op (frozen tip). Reuses the whole existing read-view query surface.
- **Export flag.** `CntDexExportMain` accepts `--rocksdb-read-mode=checkpoint`
  (`CntDexExportMain.java:767`) + `--rocksdb-checkpoint-dir=<snapshot>` (`:92`); in checkpoint mode the
  checkpoint dir **is** the source (`:96–110` — requires `--rocksdb-checkpoint-dir`, rejects a
  co-passed `--rocksdb-index`), opened via `openRocksView` → `openCheckpoint`.
- **Node-side trigger.** `RocksDbIndex.checkpoint(Path)` (`RocksDbIndex.java:1862`) is the core;
  `RocksDbCheckpointAdmin` (`RocksDbCheckpointAdmin.java` — `PATH` `:65`, `create` `:98`, `route` `:116`)
  wraps it as `POST /admin/rocksdb/checkpoint` (dedicated per-tip subdir, single-flight/`409`, sanitized
  `?name=`, logged). `BeanIndexMain` binds it **only** when `--backend=rocksdb` **and**
  `--rocksdb-checkpoint-admin-port=<port>` is set — **off by default** (`maybeStartCheckpointAdmin`,
  `BeanIndexMain.java:363`; closed in the shutdown hook).
- **Diff harness.** `scripts/cntdex-rocksdb-vs-lsm-diff.sh` — given a frozen checkpoint dir + the LSM dir
  at the same tip, runs the export against each, sorts each emitted table by key, diffs, and for
  `cnt_asset` splits any RocksDB-only rows into **SETTLED** (`first_mint_slot ≤ --lsm-tip-slot`, a real
  divergence) vs **TAIL** (benign catch-up). Shellcheck-clean; documented, not in CI (needs the real
  stores).
- **Gate.** `RocksDbVsLsmCntExportTest.cntAssetRowsAreByteIdenticalViaCheckpoint` proves the
  checkpoint-mode CNT emit is **byte-identical to the LSM oracle**; `RocksDbReadViewTest` +
  `CntDexExportMainTest` + `RocksDbCheckpointTriggerTest` cover the open mode, flag parsing, and the
  crux/admin. `:bean-index:test` green.

### Operator recipe (B3 option (a), exact frozen-tip diff)

```bash
# 1. On the serving node (started with --backend=rocksdb --rocksdb-checkpoint-admin-port=9099
#    --rocksdb-checkpoint-dir=/srv/bean-index/scratch/checkpoints), freeze the current tip:
curl -sS -XPOST 'http://127.0.0.1:9099/admin/rocksdb/checkpoint?name=b3-diff'
#    → {"status":"created","dir":"/srv/bean-index/scratch/checkpoints/checkpoint-slot<..>-..-b3-diff",...}

# 2. Diff the frozen checkpoint against the LSM at the same tip:
scripts/cntdex-rocksdb-vs-lsm-diff.sh \
  --network=mainnet \
  --checkpoint-dir=/srv/bean-index/scratch/checkpoints/checkpoint-slot<..>-..-b3-diff \
  --off-heap-index=/srv/bean-index/fg/mainnet-lsm-idx \
  --cip26-dir=/srv/bean-index/cip26-registry/mappings \
  --lsm-tip-slot=<LSM build tip slot>
```

### A diff is a CONSISTENCY check, not a correctness proof

A RocksDB-vs-LSM byte-diff confirms the **two backends agree** — but **both are our own
implementations**, so identity does not by itself prove either is *right* (a shared bug would agree with
itself). The correctness anchors stay:

- **Synthetic ground truth** — `RocksDbVsLsmCntExportTest` folds a hand-computable corpus (supply /
  first-mint / distinct-holder counts known by construction) through both paths; correctness is proven
  *by construction*, no external oracle.
- **Node self-check** — `ASSET_HOLDER_COUNT` (the projection the CNT emit reads) can be cross-checked
  against a **direct distinct-holder count from the live UTxO set** for a sampled asset, in-node.
- **External oracle** — **Koios / cardanoscan** adjudicate any *settled* divergence the harness surfaces
  (the SETTLED bucket). Use them to decide which side is wrong; never treat a green diff alone as a
  correctness certificate.
