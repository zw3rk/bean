---
type: Plan
title: "RocksDB operational performance work plan"
---

# RocksDB operational performance work plan

Date: 2026-07-01

Scope: operational bootstrap, restart, and maintenance performance for the RocksDB `bean-index`
backend. Query latency is intentionally separate: normal point/secondary reads already profile below
the 10 ms target, while heavy wildcard/leaderboard endpoints remain query-shape work.

Timing evidence: [`../reports/2026-07-01-rocksdb-mainnet-bootstrap-timings.md`](../reports/2026-07-01-rocksdb-mainnet-bootstrap-timings.md)

## Diagnosis

The current production bootstrap is functionally correct, but operationally expensive:

- Mainnet fresh RocksDB bootstrap on `idx.kalxas.com` took `2h16m13s` to serving.
- Seeded reopen was correct (`backfilled 0 blocks`, `projections=seeded`) but took `8m09s`.
- The final backfill phase was observed in `RocksDbIndex.rebuildHolderProjection`.
- The seeded reopen was observed in native `RocksDB.open`, consistent with WAL/log recovery debt.

The important distinction: these are not read-query regressions. They are build/rebuild/reopen
costs.

## Critical review of root causes

### 1. Holder projection rebuild is deliberately deferred, then rebuilt inefficiently

`RocksDbIndex.applySettled` uses `new BlockAssetDeltas(false)` during immutable backfill and deletes
`META_HOLDER_PROJECTION_VERSION` on every settled block
([RocksDbIndex.java](../../bean-index/src/main/java/com/zw3rk/bean/index/RocksDbIndex.java)).
That is a defensible optimization: it avoids per-spend match reads during settled ingest.

The cost is paid in `finishSettledBackfill`, which calls `initializeHolderProjection`. The current
rebuild:

- clears `ASSET_ADDRESS_QTY` and `ASSET_HOLDER_COUNT`,
- scans every `MATCHES` row,
- calls `decodeMatch`, which performs a `SPENT_AT` point lookup for every output,
- then calls `adjustAssetHolderDirect`, which performs read-modify-write directly against RocksDB
  per `(asset,address)`.

This is not just a sequential scan. It is a full scan plus millions of random point reads and
individual writes. That matches the observed stack and finish-phase delay.

### 2. Startup rebuild policy is too eager for dirty settled backfills

`initializeMetadata` repairs missing holder/supply projection markers during open. But the main
entrypoint opens the backend before it resumes immutable backfill. If a process restarts mid-settled
backfill with a dirty holder projection marker, open can rebuild holders, the resumed backfill can
dirty the marker again, and finish can rebuild again.

That is correct-but-wasteful. Projection state needs to distinguish `VALID`, `DIRTY`,
`BACKFILLING`, and `REBUILDING`, not just "marker present or absent".

### 3. Reopen pays WAL/log recovery

Writes use default `WriteOptions`; there is no explicit WAL disablement for disposable bulk builds,
no final `flushWal`, no all-CF flush, and no post-build compaction/finalization phase. `close()`
mainly drains and closes.

The seeded restart stack was in native `RocksDB.open` for minutes. The remote directory also had
many `.log` files. That is enough to treat WAL/log debt as a first-class operational issue, though
the exact split between WAL replay, manifest load, and compaction catch-up should be instrumented
before tuning.

### 4. Leaderboard warming may be the wrong startup boundary

`finishSettledBackfill` warms leaderboard caches. That is good for first-query latency, but bad if
it blocks health or conflates "core index is ready" with "all analytic caches are hot". The
production target should define which caches must be hot before health and which can warm
asynchronously with bounded stale/empty behavior.

## Work pages

### WP0 - Measurement and phase logging

Goal: make every long operational phase visible in logs and profile artifacts.

Steps:

1. Add a small `PhaseTimer` helper or local timing wrapper around RocksDB open, metadata init,
   projection load, immutable scan, settled apply, holder rebuild, leaderboard warm, projection
   persist, flush, compaction, and server start.
2. Add `RocksDbIndex` counters for:
   - `MATCHES` scanned during holder rebuild,
   - `SPENT_AT` lookups during holder rebuild,
   - holder `(asset,address)` updates written,
   - WAL files and total WAL bytes before/after finalization,
   - `RocksDB.open` duration.
3. Extend the backend profile script to archive RocksDB `LOG`, `OPTIONS-*`, `*.log` file sizes,
   SST count/size, manifest, and phase timings.
4. Add report generation fields for bootstrap/reopen operational timings.

Acceptance:

- Mainnet/preview profile reports show phase timings without manual journald reconstruction.
- A seeded reopen report states whether time was spent in native open, metadata init, projection
  load, backfill, or warmup.

### WP1 - Explicit projection lifecycle state

Goal: prevent accidental rebuilds at open/resume boundaries and fail closed for dirty stores.

Steps:

1. Replace marker deletion-only state with an enum persisted in `META`, for example:
   `VALID`, `BACKFILLING`, `DIRTY`, `REBUILDING`.
2. Set holder state to `BACKFILLING` before the first settled block in a backfill session.
3. Leave state `BACKFILLING` while immutable backfill is in progress.
4. In `finishSettledBackfill`, transition `BACKFILLING -> REBUILDING -> VALID` only after the
   holder projection is fully rebuilt and flushed.
5. On open:
   - if state is `VALID`, do not rebuild,
   - if state is `BACKFILLING` and `--immutabledb` is present, resume without rebuilding,
   - if state is `BACKFILLING`/`DIRTY` without `--immutabledb`, fail closed with an operator repair
     message,
   - if state is `REBUILDING`, discard/rebuild the projection intentionally.
6. Add a repair flag only if operators need manual recovery without immutable backfill.

Tests:

- Restart mid-settled-backfill resumes without rebuilding holders before the resumed scan.
- Dirty holder state without `--immutabledb` fails closed.
- Rebuild interruption does not serve stale holder counts.

Acceptance:

- A mid-backfill restart does not perform duplicate holder rebuild work.
- Startup logs state the projection lifecycle decision.

### WP2 - Bulk holder rebuild v1: remove avoidable random reads and individual writes

Goal: make the existing rebuild algorithm much cheaper without changing the on-disk schema.

Steps:

1. Add a decode path for create-only matches that does not look up `SPENT_AT`.
2. Iterate `MATCHES` and `SPENT_AT` in key order together, instead of calling `db.get(SPENT_AT)` for
   every match.
3. For each unspent match, emit holder quantity deltas into a chunked in-memory map bounded by a
   configurable entry limit.
4. Flush holder quantities using `WriteBatch`, not per-key direct writes.
5. Build holder counts from the flushed holder quantity map or in a second sequential pass over
   `ASSET_ADDRESS_QTY`.
6. Use `ReadOptions.setFillCache(false)` for rebuild scans.

Tests:

- Holder rebuild ignores spent outputs using a merge iterator fixture.
- Same asset/address across many outputs sums correctly.
- Same-block create/spend and duplicate holders remain correct.
- Synthetic large fixture compares old/new holder projections byte-for-byte.

Acceptance:

- Holder rebuild has no per-match `SPENT_AT` point lookup.
- Holder rebuild writes are batched.
- Mainnet-scale holder rebuild time is materially reduced and logged.

### WP3 - Bulk holder rebuild v2: atomic rebuild/publish

Goal: make holder rebuild crash-safe and reduce clear/tombstone cost.

Steps:

1. Build holder projection into temporary column families or a temporary RocksDB directory.
2. Publish with an atomic state transition only after all holder CFs are complete.
3. Avoid `clearColumnFamily` tombstone storms where possible:
   - drop/recreate projection CFs when available, or
   - use versioned projection keys and later compact old versions.
4. Compact the holder projection CFs after publish.
5. Store rebuild metadata: source tip, source match count, started/completed timestamps, row counts.

Tests:

- Kill/reopen during temporary rebuild does not serve partial holder data.
- Successful rebuild atomically exposes the new holder count.
- Old projection data is not visible after publish.

Acceptance:

- Rebuild is restart-safe.
- Rebuild does not accumulate unbounded tombstones.

### WP4 - RocksDB build/finalization mode

Goal: convert fresh RocksDB bootstraps into an explicit build/finalize/publish workflow.

Steps:

1. Add a build-only mode or operational path that writes to a generation directory rather than
   directly to `current`.
2. For disposable generation builds, consider WAL-disabled writes or reduced WAL durability because
   a failed generation is discarded.
3. At successful end:
   - finish holder projections,
   - persist projection bundle,
   - flush all column families,
   - flush/sync WAL if WAL is enabled,
   - compact high-churn CFs,
   - write a ready marker with tip and projection state,
   - atomically move/symlink generation to `current`.
4. Keep live-follow writes on durable WAL-enabled options.

Tests:

- Failed generation never replaces `current`.
- Successful generation reopens with `backfilled 0`.
- First reopen after finalization is bounded and does not replay large WAL debt.

Acceptance:

- Fresh mainnet build can be interrupted without damaging current.
- First restart after build is on the order of seconds, not minutes.

### WP5 - WAL/reopen controls for live serving

Goal: keep normal restarts bounded after live-follow operation.

Steps:

1. Add explicit clean-shutdown finalization:
   - stop ingest,
   - persist projection bundle,
   - flush memtables,
   - flush WAL,
   - optionally compact small/dirty CFs if shutdown budget allows.
2. Configure bounded WAL debt with RocksDB options such as max total WAL size and write-buffer
   manager constraints, after measuring current defaults.
3. Expose WAL/SST debt in `/metrics` or startup logs.
4. Add a restart smoke that measures first and second reopen time.

Tests:

- Clean shutdown followed by reopen is bounded on a synthetic large DB.
- Dirty shutdown still recovers correctly.
- WAL file count/bytes fall after clean shutdown finalization.

Acceptance:

- Seeded reopen after clean restart meets the operational target.
- Dirty reopen remains correct, with logged recovery cost.

### WP6 - Health boundary and asynchronous warmup

Goal: avoid blocking service health on caches that can be warmed safely after startup.

Steps:

1. Define readiness levels:
   - storage open,
   - projections restored,
   - required query surfaces serving,
   - analytic caches warmed.
2. Move leaderboard cache warming behind a background executor, or make first query populate it with
   bounded latency and clear progress reporting.
3. Keep correctness gates synchronous: do not serve if projection bundle is missing/mismatched.
4. Add health fields for warmup state if clients need to distinguish "serving" from "fully warm".

Tests:

- Health comes up before optional warmup completes.
- Leaderboard query during warmup returns correct data or a deliberate temporary status.
- Warmup interruption does not corrupt caches.

Acceptance:

- Core health is not blocked on nonessential cache warming.

### WP7 - Cleanup and retention runbook

Goal: make remote cleanup safe and repeatable.

Steps:

1. Add a read-only audit command that lists active process bundle paths, active RocksDB `current`
   paths, old generation directories, release checkouts, and reclaimable bytes.
2. Define retention policy:
   - keep active `current` dirs,
   - keep one known-good rollback generation per network,
   - keep the active dist and one rollback dist,
   - keep the source checkout/bundle for the active commit,
   - delete failed/partial generations after acceptance.
3. Add a cleanup script with `--dry-run` default and explicit `--apply`.
4. Record cleanup actions in a report before deletion.

Current cleanup candidates on `idx.kalxas.com`:

- Stale mainnet RocksDB dirs: approximately `99G`.
- Old non-active dist dirs: approximately `2.8G`.
- Old release checkouts/bundles: approximately `7.0G`.

Acceptance:

- Cleanup can be reviewed before deletion.
- No active process or rollback target is removed.

## Suggested execution order

1. WP0 first. Do not tune blind.
2. WP1 next. It prevents duplicate rebuilds and makes recovery semantics explicit.
3. WP2 next. It directly attacks the observed holder rebuild hot path with low schema risk.
4. WP5 in parallel with WP2 if scoped to clean-shutdown flush/reopen tests.
5. WP4 after WP2/WP5, because build-only WAL choices depend on measured flush/reopen behavior.
6. WP3 if WP2 is not enough or if crash-safe rebuild publishing becomes a release gate.
7. WP6 once restart/build phases are measured and bounded.
8. WP7 can be done immediately, but only with a dry-run first.

## Promotion gate

Before calling RocksDB operationally settled for all networks:

- Fresh preview/preprod/mainnet build timing is recorded automatically.
- Clean seeded reopen is below the chosen target on all three networks.
- Dirty restart recovery is tested and documented.
- Holder rebuild has phase-level logs and bounded recovery semantics.
- Remote cleanup runbook has been exercised in dry-run mode.

